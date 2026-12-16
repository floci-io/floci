#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/query-services.json from botocore's models.

A Query request that arrives without a usable credential scope is routed by its `Action` and the
`Version` it declares (`AwsQueryController.inferServiceFromAction`), and IAM enforcement authorizes
it under the service that routing picks. Routing therefore needs, for every Query service Floci
serves, the API versions its clients declare and every operation its model defines. This script
keeps exactly that, read from the service models, so a name a service defines reaches it whether or
not Floci implements it yet: an unimplemented one answers from the right service instead of falling
through to SQS.

Which services there are, and which botocore models each one serves, is Floci's choice and stays in
SERVICES below: the protocol field cannot pick them (SQS's model is JSON only now, CloudWatch lists
three protocols), RDS's scope also serves DocumentDB and Neptune, and Elastic Load Balancing serves
both of its APIs. The order the services are tried in is `AwsQueryController`'s.

The models are botocore's `<model>/<apiVersion>/service-2.json` (Apache-2.0,
https://github.com/boto/botocore), every API version botocore ships of each: an SDK built on an older one
still declares its `Version` (EC2's 2014-09-01 through 2016-11-15) and calls the operations it has. A service's
`apiVersions` are those of every version, its `operations` those of its models' latest versions, which a request
declaring a current version is routed by, and `olderVersions` gives the operations of each version no model of the
service has as its latest, so a request declaring one is routed by what that version has: RDS's 2014-09-01 has no
`DescribeAccountAttributes`, so EC2's request of that version naming it is not RDS's. They are located, in order, at
`--botocore-data`, the `local/aws/botocore` checkout, then the installed `botocore` package, which
`requirements.txt` pins so CI regenerates the same bytes.

Run from anywhere in the repo:
    python3 tools/aws/regen_query_services.py            # rewrite the vendored file in place
    python3 tools/aws/regen_query_services.py --check    # exit 1 when the vendored file is stale
"""
from __future__ import annotations

import argparse
import functools
import gzip
import json
import sys
from pathlib import Path

from regen_partitions import latest_version, resolve_botocore_data, strip_source, version_dirs

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/query-services.json"

# Floci's Query service name, as the credential scope names it, and the botocore models it serves.
SERVICES: dict[str, tuple[str, ...]] = {
    "autoscaling": ("autoscaling",),
    "cloudformation": ("cloudformation",),
    "ec2": ("ec2",),
    "elasticache": ("elasticache",),
    "elasticbeanstalk": ("elasticbeanstalk",),
    "elasticloadbalancing": ("elbv2", "elb"),
    "email": ("ses",),
    "iam": ("iam",),
    "monitoring": ("cloudwatch",),
    "rds": ("rds", "docdb", "neptune"),
    "redshift": ("redshift",),
    "sns": ("sns",),
    "sqs": ("sqs",),
    "sts": ("sts",),
}


def latest_model_dir(data: Path, model: str) -> Path:
    """The model's directory for its latest API version, which is what current SDKs send."""
    version = latest_version(data / model)
    if version is None:
        raise SystemExit(f"error: no API version of {model} under {data}")
    return version


# Beside a model's latest API version, each older one botocore ships is read under `<model>@<apiVersion>`; the latest
# keeps the model's own name, so a table naming models names the ones current SDKs send.
VERSION_MARK = "@"


def model_dirs(data: Path, model: str) -> list[Path]:
    """The model's directory for each API version botocore ships of it, oldest first: the last is what current SDKs
    send, and each other one what an SDK built on it still sends (Lambda's 2014-11-11 AddEventSource, CloudFront's
    routes under `/2014-05-31/`)."""
    versions = version_dirs(data / model)
    if not versions:
        raise SystemExit(f"error: no API version of {model} under {data}")
    return versions


def versioned_models(data: Path, model: str) -> dict[str, dict]:
    """Every API version of the model: the latest under the model's own name, each older one under
    `<model>@<apiVersion>` (`client_of` gives the model's name back)."""
    *older, latest = model_dirs(data, model)
    return {model: _version_model(latest),
            **{f"{model}{VERSION_MARK}{path.name}": _version_model(path) for path in older}}


@functools.lru_cache(maxsize=32)
def _version_model(directory: Path) -> dict:
    """An API version's model, kept while a generator reads one namespace's operations in turn: the request resources
    read every model of a namespace's clients for each operation, EC2's eight API versions among them. Its callers
    only read it."""
    return load_model(directory)


def client_of(key: str) -> str:
    """The model an API version's key is of: `lambda` for `lambda@2014-11-11`, a model's own name for itself."""
    return key.split(VERSION_MARK, 1)[0]


def load_model(directory: Path) -> dict:
    plain = directory / "service-2.json"
    if plain.exists():
        return json.loads(plain.read_text(encoding="utf-8"))
    compressed = plain.with_name(plain.name + ".gz")
    if compressed.exists():
        with gzip.open(compressed, "rt", encoding="utf-8") as f:
            return json.load(f)
    raise SystemExit(f"error: {plain} not found")


def build(models: dict[str, dict[str, dict]], provenance: str) -> dict:
    """The vendored document from each service's loaded models, by the key `versioned_models` gives each."""
    services = {}
    for name in sorted(models):
        loaded = models[name]
        versions = sorted({model["metadata"]["apiVersion"] for model in loaded.values()})
        operations = sorted({operation for key, model in loaded.items() if key == client_of(key)
                             for operation in model["operations"]})
        services[name] = {"apiVersions": versions, "operations": operations}
        current = {model["metadata"]["apiVersion"] for key, model in loaded.items() if key == client_of(key)}
        older: dict[str, set[str]] = {}
        for key, model in loaded.items():
            if model["metadata"]["apiVersion"] not in current:
                older.setdefault(model["metadata"]["apiVersion"], set()).update(model["operations"])
        if older:
            services[name]["olderVersions"] = {version: sorted(found) for version, found in sorted(older.items())}
    return {
        "_source": {
            "generator": "tools/aws/regen_query_services.py",
            "botocore": provenance,
        },
        "services": services,
    }


def load_models(data: Path) -> dict[str, dict[str, dict]]:
    """Every API version of each model of each service (`versioned_models`), by service."""
    return {name: {key: model for botocore_model in models
                   for key, model in versioned_models(data, botocore_model).items()}
            for name, models in SERVICES.items()}


def render(doc: dict) -> str:
    return json.dumps(doc, indent=2, sort_keys=False) + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--check", action="store_true", help="exit 1 when the vendored file differs from a fresh generation")
    parser.add_argument("--botocore-data", type=Path, help="botocore data directory")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)

    data, provenance = resolve_botocore_data(args.botocore_data)
    fresh = render(build(load_models(data), provenance))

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
