#!/usr/bin/env python3
"""Regenerate src/main/aws-sdk-models/<service>.json from botocore's models.

A universal target, `aws-sdk:<service>:<apiAction>`, carries the request of any AWS SDK action, and a Step Functions
task of the same form also gives its response. These files hold what such a request is written from: the protocol, the
headers' values, each operation's input shape, and for every shape reachable from one its type and members. A REST file also gives each operation's method and URI, a structure's payload
member, and where a member goes and under what name. A Query file gives the API version. A Query or REST XML file gives
the names of a list's items and of a map's keys and values where they are not `member`, `key` and `value`. A REST XML
file also gives the element that holds an operation's body, the namespaces, the attributes and the flattened lists.

A file is written for each model whose requests are signed with a credential scope Floci's service catalog serves
(`served_namespaces.credential_scopes` reads them), so a service Floci adds gets its file at the next regeneration and
`--check` fails until then. The catalog also has to route a CBOR service by its target prefix, as it finds such a
service by that and not by the scope (`served_namespaces.rpc_v2_services`). It is named as Step Functions names the
service (`regen_eventbridgev2_universal_targets.py` gives the rule). An operation is keyed by its action name, which is its name
with the first letter lowered, and a line holds one operation or one shape, so a botocore bump shows as the lines of the
operations and shapes that changed. A member that is a plain scalar names its type in place of a shape. A structure
member carries as `sdkName` the name the AWS SDK for Java gives it, which is how a universal target's Input names it,
where that is not the model's name, and as `sdkAliases` the other names AWS takes for it. An operation carries as
`sdkName` the name its request class is made of in the same case. A member the SDK streams is marked `streaming`, and a
structure that holds any JSON value `document`.

A file also holds what a response is read from: each operation's output shape with the shapes reachable from it, and
as `errors` the exception class the AWS SDK for Java makes of each error an operation gives. An operation that answers
with an event stream is marked `eventStream`, as Step Functions has no such task. EC2 names a member in a response as
it does in a request with the first letter lowered, and a member it names otherwise has a `responseName`. It names the
items of a list in a response `item` where the list has no `memberName`. The answer to a HEAD request has no body, so
an operation that sends one has as `notFound` the error it gives. An operation whose answer the SDK shortens ids in,
such as `/hostedzone/Z1` to `Z1`, has them as `shortIds`. A structure of a response names the members it always has as
`required`, which Step Functions checks a mocked task result for.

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

import vendored_sources
from regen_eventbridgev2_universal_targets import (action_name, load_models, member_name, sdk_name, service_name,
                                                   streamed)
from regen_partitions import resolve_botocore_data
from request_shapes import reached, referred
from served_namespaces import CATALOG, credential_scopes, rpc_v2_services

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/aws-sdk-models"

METADATA = {"json": ("jsonVersion", "targetPrefix", "endpointPrefix", "signingName"),
            "rest-json": ("endpointPrefix", "signingName"),
            "query": ("apiVersion", "endpointPrefix", "signingName"),
            "ec2": ("apiVersion", "endpointPrefix", "signingName"),
            "rest-xml": ("endpointPrefix", "signingName"),
            "smithy-rpc-v2-cbor": ("targetPrefix", "endpointPrefix", "signingName")}
REST_MEMBER = ("location", "locationName", "jsonvalue")
# AWS takes `Null` for DynamoDB's NULL beside the SDK's `Nul`, and the SDK's new names of S3's copy requests beside
# `Bucket` and `Key`, measured with CreateSchedule (floci-io/floci#12084, floci-io/floci#12755).
ALSO_NAMED = {("dynamodb", "AttributeValue", "NULL"): ["Null"],
              **{("s3", request, key): [f"Destination{key}"]
                 for request in ("CopyObjectRequest", "UploadPartCopyRequest") for key in ("Bucket", "Key")}}
# The ids the AWS SDK for Java cuts up to their last slash, and the operations it does so for:
# https://github.com/aws/aws-sdk-java-v2/blob/f413a8ee8c0fc734ce4944012d60bc9ee349fe6e/services/route53/src/main/java/software/amazon/awssdk/services/route53/internal/Route53IdInterceptor.java
SHORT_IDS = {"route53": (
    ("ActivateKeySigningKey", "ChangeResourceRecordSets", "CreateHealthCheck", "CreateHostedZone", "CreateKeySigningKey",
     "CreateReusableDelegationSet", "DeactivateKeySigningKey", "DeleteHostedZone", "DeleteKeySigningKey",
     "DisableHostedZoneDNSSEC", "EnableHostedZoneDNSSEC", "GetChange", "GetHealthCheck", "GetHostedZone",
     "GetReusableDelegationSet", "ListHealthChecks", "ListHostedZones", "ListResourceRecordSets",
     "ListReusableDelegationSets"),
    ("AliasTarget.HostedZoneId", "ChangeInfo.Id", "DelegationSet.Id", "HealthCheck.Id", "HostedZone.Id",
     "ResourceRecordSet.HealthCheckId", "ResourceRecordSet.SetIdentifier"))}
SCALARS = ("string", "integer", "long", "boolean", "timestamp", "blob", "double", "float")


def protocol_of(model: dict) -> str | None:
    """The protocol a request to `model` is written in: the first of `METADATA` it speaks."""
    spoken = (model["metadata"].get("protocol"), *model["metadata"].get("protocols", []))
    return next((protocol for protocol in METADATA if protocol in spoken), None)


def error_code(shapes: dict, shape: str) -> str:
    return shapes[shape].get("error", {}).get("code", shape)


def exception_name(shape: str) -> str:
    """The exception class the AWS SDK for Java makes of an error shape."""
    name = sdk_name(shape.removesuffix("Fault"))
    return name if shape.endswith("Exception") else name + "Exception"


def reduce(model: dict) -> dict:
    """What a request to any operation of `model` is written from, and its response read from."""
    service = service_name(model["metadata"].get("serviceId", ""))
    shapes = model["shapes"]
    protocol = protocol_of(model)
    rest = protocol in ("rest-json", "rest-xml")
    query = protocol in ("query", "ec2")
    xml = protocol == "rest-xml"

    def plain(name: str) -> bool:
        return shapes[name]["type"] in SCALARS and "timestampFormat" not in shapes[name]

    def ref(name: str) -> str:
        return shapes[name]["type"] if plain(name) else name

    def wire_name(key: str, spec: dict) -> str:
        name = spec.get("locationName", key)
        return spec.get("queryName", name[:1].upper() + name[1:]) if protocol == "ec2" else name

    def namespace(spec: dict) -> dict:
        """The attribute that declares the namespace of `spec`, if it has one."""
        if "xmlNamespace" not in spec:
            return {}
        prefix = spec["xmlNamespace"].get("prefix")
        return {"xmlNamespace": {f"xmlns:{prefix}" if prefix else "xmlns": spec["xmlNamespace"]["uri"]}}

    answered = set(reached([operation["output"]["shape"] for operation in model["operations"].values()
                            if "output" in operation], lambda name: referred(shapes[name])))

    def traits(spec: dict) -> dict:
        """A reference to a shape has the shape's own traits where it gives none."""
        return {**shapes[spec["shape"]], **spec} if xml else spec

    def named(owner: str, key: str, spec: dict) -> dict:
        entry = {"shape": ref(spec["shape"])}
        if xml:
            spec = traits(spec)
            entry.update({trait: True for trait in ("flattened", "xmlAttribute") if spec.get(trait)}, **namespace(spec))
        if rest:
            entry.update({trait: spec[trait] for trait in REST_MEMBER if trait in spec})
        if query and wire_name(key, spec) != key:
            entry["locationName"] = wire_name(key, spec)
        if protocol == "ec2" and owner in answered:
            sent = wire_name(key, spec)
            given = spec.get("locationName", key)
            if given != sent[:1].lower() + sent[1:]:
                entry["responseName"] = given
        if streamed(model, spec):
            entry["streaming"] = True
        name = member_name(model, owner, key)
        if name != key:
            entry["sdkName"] = name
        if (service, owner, key) in ALSO_NAMED:
            entry["sdkAliases"] = ALSO_NAMED[service, owner, key]
        return entry

    def entry(name: str) -> dict:
        if name in SCALARS:
            raise ValueError(f"the shape {name} is named as a scalar type is")
        shape = shapes[name]
        kept: dict = {"type": shape["type"]}
        if shape.get("flattened") and (query or xml and shape["type"] == "map"):
            raise ValueError(f"the {shape['type']} {name} is flattened, which the writer of {protocol} does not write")
        if shape["type"] == "structure":
            kept["members"] = {key: named(name, key, spec) for key, spec in shape.get("members", {}).items()}
            if rest and "payload" in shape:
                kept["payload"] = shape["payload"]
            if shape.get("document"):
                kept["document"] = True
            if name in answered and shape.get("required"):
                kept["required"] = shape["required"]
        elif shape["type"] == "list":
            kept["member"] = ref(shape["member"]["shape"])
            if protocol in ("query", "rest-xml") and "locationName" in traits(shape["member"]):
                kept["memberName"] = traits(shape["member"])["locationName"]
            if protocol == "ec2" and name in answered and shape["member"].get("locationName", "item") != "item":
                kept["memberName"] = shape["member"]["locationName"]
        elif shape["type"] == "map":
            kept["value"] = ref(shape["value"]["shape"])
            if query or xml:
                kept.update({f"{part}Name": traits(shape[part])["locationName"] for part in ("key", "value")
                             if "locationName" in traits(shape[part])})
        elif "timestampFormat" in shape:
            kept["timestampFormat"] = shape["timestampFormat"]
        return kept

    def streams(operation: dict, end: str) -> bool:
        """EventBridge Scheduler answers that an action whose request is an event stream is not valid."""
        members = shapes[operation[end]["shape"]].get("members", {}) if end in operation else {}
        return any(shapes[member["shape"]].get("eventstream") for member in members.values())

    operations = {}
    for name, operation in sorted(model["operations"].items()):
        if streams(operation, "input"):
            continue
        if action_name(name)[:1].upper() + action_name(name)[1:] != name:
            raise ValueError(f"the operation {name} is not its action name with the first letter raised")
        call = {"method": operation["http"]["method"], "uri": operation["http"]["requestUri"]} if rest else {}
        if "input" in operation:
            call["input"] = operation["input"]["shape"]
            if xml:
                call.update(namespace(operation["input"]))
                if "locationName" in operation["input"]:
                    call["locationName"] = operation["input"]["locationName"]
        if streams(operation, "output"):
            call["eventStream"] = True
        elif "output" in operation:
            call["output"] = operation["output"]["shape"]
        if call.get("method") == "HEAD" and len(operation.get("errors", [])) == 1:
            call["notFound"] = error_code(shapes, operation["errors"][0]["shape"])
        shortened, ids = SHORT_IDS.get(service, ((), ()))
        if name in shortened:
            given = reached([operation["output"]["shape"]], lambda name: referred(shapes[name]))
            call["shortIds"] = [member for member in ids if member.split(".")[0] in given]
        if sdk_name(name) != name:
            call["sdkName"] = sdk_name(name)
        operations[action_name(name)] = call
    roots = [call[end] for call in operations.values() for end in ("input", "output") if end in call]
    kept = {name: entry(name)
            for name in reached(roots, lambda name: [child for child in referred(shapes[name]) if not plain(child)])}
    metadata = {"protocol": protocol,
                **{key: model["metadata"][key] for key in METADATA[protocol] if key in model["metadata"]}}
    errors = {error["shape"] for operation in model["operations"].values() for error in operation.get("errors", [])}
    codes = {shape if protocol in ("json", "smithy-rpc-v2-cbor") else error_code(shapes, shape): exception_name(shape)
             for shape in errors}
    return {"metadata": metadata, "operations": operations, "shapes": dict(sorted(kept.items())),
            "errors": dict(sorted(codes.items()))}


def served_scopes() -> set[str]:
    return set().union(*credential_scopes(CATALOG.read_text(encoding="utf-8")))


def served(models: dict[str, dict], scopes: set[str]) -> dict[str, dict]:
    """The models whose requests are signed with one of `scopes`."""
    return {name: model for name, model in models.items()
            if model["metadata"].get("signingName", model["metadata"].get("endpointPrefix")) in scopes}


def written(models: dict[str, dict], scopes: set[str], rpc_v2: set[str]) -> dict[str, dict]:
    return {name: model for name, model in served(models, scopes).items() if protocol_of(model)
            and (protocol_of(model) != "smithy-rpc-v2-cbor" or model["metadata"]["targetPrefix"] in rpc_v2)}


def render(document: dict) -> str:
    lines = ["{", ' "metadata": ' + json.dumps(document["metadata"]) + ","]
    sections = [key for key in document if key != "metadata"]
    for key in sections:
        lines.append(f" {json.dumps(key)}: {{")
        lines += vendored_sources.member_lines(document[key], "  ")
        lines.append(" }" + ("" if key == sections[-1] else ","))
    lines.append("}")
    return "\n".join(lines) + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--check", action="store_true", help="exit 1 when a vendored file differs from a fresh generation")
    parser.add_argument("--botocore-data", type=Path, help="botocore data directory")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)

    data, provenance = resolve_botocore_data(args.botocore_data)
    fresh = {f"{name}.json": render(reduce(model)) for name, model in written(
        load_models(data), served_scopes(), rpc_v2_services(CATALOG.read_text(encoding="utf-8"))).items()}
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
