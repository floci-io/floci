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
  "can contain a wildcard ... as long as the account ID is fixed" or MEASURED records the service answering so;
- where its page lists an access point policy read otherwise (`accessPointPolicies`): the network origins an item
  says make an access point "always considered non-public", and the trusted keys an item says grant "a set of access
  points" publicly, which lose their fixed-account allowance in an access point policy.

and, under `blockPublicAccess`, for each service whose settings the vendored source reads: the URIs of the predefined
groups a grant to which makes an ACL public (`publicAclGrantees`), each the one URI of the list of predefined groups
the page's sentence links to whose last segment is a group the sentence names; for each setting, whether the table says
an access point's setting acts as its bucket's for a request made through it (`passthrough`) and the calls the setting
refuses (`refuses`), each with the ways it is refused: on the resource the call is made on (`{}`), or in a scope a
sentence of the table names, in its words (`{"scope": "that are made through the access point"}`); and the calls said
to return the effective permissions under a setting (`effectivePermissions`). The calls come from three places, all
kept:

- botocore's model (Apache-2.0, https://github.com/boto/botocore, the pinned release) documents each setting of a
  bucket's (`s3`) and an account's (`s3control`) `PublicAccessBlockConfiguration`: "PUT Bucket ACL and PUT Object ACL
  calls fail if the specified ACL is public", "reject calls to PUT Bucket policy if the specified bucket policy allows
  public access". A name is the operation it spells in botocore's model, or that its words spell joined
  (`PUT Bucket ACL`, PutBucketAcl), or the one operation whose route is the method it names on the resource it names
  with no subresource (`PUT Bucket`, `PUT /{Bucket}`, CreateBucket); a call refused on the resource;
- each sentence of the service's settings table the fetcher read: a call in the scope it names, else on the resource;
- each handler of AWS's emulator refusing a request on a setting, the operation its file is named for in botocore's
  model of its crate's service, refused on the resource.

Where the emulator words a handler's refusal with a constant naming the setting, that constant's text is the message
the handler's operation is refused with (`messages`, by the operation): "public ACLs are prevented by the
BlockPublicAcls setting in S3 Block Public Access." for CreateMultipartUpload.

A name none of these rules gives one operation of, or a call two settings are said to refuse, is refused: a call
carries one document a setting reads as public, its ACL or its policy. The fetcher picks the keys out of each page's
code and reads each sentence, and MEASURED holds only what AWS answered. `--check` is offline: the file is what the
vendored source, botocore and MEASURED give.

Run from anywhere in the repo:
    python3 tools/aws/regen_public_access_trusted_keys.py          # rewrite the generated file
    python3 tools/aws/regen_public_access_trusted_keys.py --check  # offline: the file is what its sources give
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
from pathlib import Path

from regen_partitions import resolve_botocore_data
from request_shapes import REPO_ROOT, generator_name, load_model, render

OUTPUT = REPO_ROOT / "src/main/resources/aws/public-access-trusted-keys.json"
SOURCE = REPO_ROOT / "tools/aws/sources/public-access-trusted-keys.json"
# botocore's models of the services whose calls the block public access settings refuse, by the service of the
# settings: the shape documenting the settings is read in each, and a call is named in any of them.
MODELS = {"s3": {"s3": Path("s3/2006-03-01"), "s3control": Path("s3control/2018-08-20")}}
SETTINGS_SHAPE = "PublicAccessBlockConfiguration"
BOTOCORE_FAIL_RE = re.compile(r"^(?P<operations>.+?) calls fail if .+\.$")
BOTOCORE_REJECT_RE = re.compile(r"\bcauses Amazon S3 to reject calls to (?P<operations>.+?) if the specified .+? "
                                r"allows public access\.")
LIST_SPLIT_RE = re.compile(r",? and |, ")
ROUTE_NAME_RE = re.compile(r"^(?P<method>[A-Z]+) (?P<resource>[A-Z][a-z]+)$")
SNAKE_RE = re.compile(r"(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")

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


def access_point_policies(source: dict, services: dict[str, dict]) -> dict[str, dict]:
    """Where each service reads an access point policy otherwise than a bucket policy: the network origins whose access
    point is never public, and the trusted keys whose value naming a set of access points leaves the policy public."""
    found = {}
    for service, listed in sorted(source.get("accessPointExceptions", {}).items()):
        items = listed["items"]
        public_set = sorted({key for item in items for key in item.get("publicSet", [])})
        unknown = sorted(set(public_set) - set(services.get(service, {})))
        if unknown:
            raise ValueError(f"{service} gives {unknown} a set of access points but trusts no such key")
        found[service] = {
            "nonPublicNetworkOrigins": sorted({item["nonPublicOrigin"] for item in items if "nonPublicOrigin" in item}),
            "publicSetKeys": public_set,
        }
    return found


def sentences(documentation: str) -> list[str]:
    """The sentences of a botocore documentation string, its paragraphs and list items each read as text."""
    found = []
    for paragraph in re.findall(r"<p>(.*?)</p>", documentation, re.S):
        said = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", paragraph))).strip()
        found += [sentence for sentence in re.split(r"(?<=\.)\s+(?=[A-Z])", said) if sentence]
    return found


def operation_named(models: dict[str, dict], name: str) -> str:
    """The one operation of the models a name gives: the operation it spells, the one its words spell joined, or the one
    whose route is the method it names on the resource it names, with no subresource."""
    operations = {operation for model in models.values() for operation in model["operations"]}
    if name in operations:
        return name
    joined = "".join(word[:1].upper() + word[1:].lower() for word in name.split())
    if joined in operations:
        return joined
    route = ROUTE_NAME_RE.match(name)
    if route:
        routed = {operation for model in models.values() for operation, shape in model["operations"].items()
                  if shape["http"]["method"] == route["method"]
                  and shape["http"]["requestUri"] == "/{" + route["resource"] + "}"}
        if len(routed) == 1:
            return routed.pop()
    raise ValueError(f"no one operation of botocore's models is named {name!r}")


def botocore_refusals(models: dict[str, dict]) -> list[tuple[str, str, str | None]]:
    """Each call botocore's documentation of a setting says fails: (setting, operation, no scope)."""
    found = []
    for service, model in sorted(models.items()):
        shape = model["shapes"].get(SETTINGS_SHAPE)
        if shape is None:
            continue
        for setting, member in sorted(shape["members"].items()):
            documentation = member.get("documentation") or model["shapes"][member["shape"]].get("documentation", "")
            for sentence in sentences(documentation):
                said = BOTOCORE_FAIL_RE.match(sentence) or BOTOCORE_REJECT_RE.search(sentence)
                if said:
                    found += [(setting, operation_named(models, name), None)
                              for name in LIST_SPLIT_RE.split(said["operations"])]
    return found


def table_refusals(settings: dict, models: dict[str, dict]) -> list[tuple[str, str, str | None]]:
    """Each call the settings table says a setting refuses, with the scope its sentence names, in its words."""
    found = [(row["setting"], operation_named(models, name), sentence.get("scope"))
             for row in settings["rows"] for sentence in row["sentences"] for name in sentence.get("operations", [])]
    refused = {(setting, operation) for setting, operation, _ in found}
    for row in settings["rows"]:
        for sentence in row["sentences"]:
            opposed = sentence.get("opposedTo")
            for name in opposed["rejects"] if opposed else []:
                if (opposed["setting"], operation_named(models, name)) not in refused:
                    raise ValueError(f"the settings table says {opposed['setting']} rejects {name} but names no such "
                                     f"call of it")
    return found


def handler_operation(model: dict, client: str, file: str) -> str:
    """The operation of botocore's model of `client` an emulator handler's file is named for."""
    named = [operation for operation in model["operations"]
             if SNAKE_RE.sub("_", operation).lower() == file.removesuffix(".rs")]
    if len(named) != 1:
        raise ValueError(f"botocore's {client} model has {len(named)} operations named {file}, not one")
    return named[0]


def emulator_refusals(emulator: dict, models: dict[str, dict]) -> list[tuple[str, str, str | None]]:
    """Each operation whose handler in AWS's emulator refuses a request on a setting, refused on the resource."""
    found = []
    for setting, clients in sorted(emulator["refuses"].items()):
        for client, files in sorted(clients.items()):
            found.extend((setting, handler_operation(models[client], client, file), None) for file in files)
    return found


def emulator_messages(emulator: dict, models: dict[str, dict]) -> dict[str, dict[str, str]]:
    """For each setting, the message each operation whose handler in AWS's emulator words its refusal with a constant
    is refused with, by the operation; a handler the emulator does not say refuses the setting is refused."""
    found: dict[str, dict[str, str]] = {}
    for setting, clients in sorted(emulator.get("messages", {}).items()):
        for client, handlers in sorted(clients.items()):
            for file, message in sorted(handlers.items()):
                if file not in emulator["refuses"].get(setting, {}).get(client, []):
                    raise ValueError(f"the emulator words a refusal on {setting} by {client}'s {file}, which it "
                                     f"does not say refuses the setting")
                found.setdefault(setting, {})[handler_operation(models[client], client, file)] = message
    return found


def public_acl_grantees(public_acls: dict) -> list[str]:
    """The URIs of the predefined groups a grant to which makes an ACL public: for each group the sentence names, the
    one URI of the list of predefined groups it links to whose last segment is the group."""
    uris = public_acls["predefinedGroups"]["uris"]
    found = []
    for group in public_acls["groups"]:
        named = [uri for uri in uris if uri.rstrip("/").rsplit("/", 1)[-1] == group]
        if len(named) != 1:
            raise ValueError(f"the list of predefined groups gives {group} {len(named)} URIs, not one")
        found.append(named[0])
    return sorted(found)


def block_public_access(source: dict, models: dict[str, dict[str, dict]]) -> dict[str, dict]:
    """For each service whose settings the source reads, the grantees making an ACL public, the calls each setting
    refuses with the ways each is refused, and the calls said to return the effective permissions."""
    found = {}
    for service, settings in sorted(source.get("settings", {}).items()):
        service_models = models[service]
        refusals = botocore_refusals(service_models) + table_refusals(settings, service_models)
        refusals += emulator_refusals(source["emulator"][service], service_models)
        refuses: dict[str, dict[str, set[str]]] = {}
        for setting, operation, scope in refusals:
            refuses.setdefault(setting, {}).setdefault(operation, set()).add(scope or "")
        refused_by: dict[str, list[str]] = {}
        for setting, operations in sorted(refuses.items()):
            for operation in operations:
                refused_by.setdefault(operation, []).append(setting)
        twice = {operation: by for operation, by in sorted(refused_by.items()) if len(by) > 1}
        if twice:
            raise ValueError(f"{service}'s settings are each said to refuse one call: {twice}")
        passthrough = {row["setting"] for row in settings["rows"]
                       if any(sentence.get("passthrough") for sentence in row["sentences"])}
        messages = emulator_messages(source["emulator"][service], service_models)
        entries = {setting: {"passthrough": setting in passthrough,
                             "refuses": {operation: [{"scope": scope} if scope else {} for scope in sorted(scopes)]
                                         for operation, scopes in sorted(refuses[setting].items())},
                             **({"messages": messages[setting]} if setting in messages else {})}
                   for setting in sorted(refuses)}
        effective: dict[str, set[str]] = {}
        for paragraph in settings.get("effective", []):
            if len(paragraph["settings"]) != 1:
                raise ValueError(f"{service}'s paragraph on effective permissions names {paragraph['settings']}, "
                                 f"not one setting")
            effective.setdefault(paragraph["settings"][0], set()).update(
                operation_named(service_models, name) for name in paragraph["operations"])
        found[service] = {"settings": entries,
                          "effectivePermissions": {setting: sorted(operations)
                                                   for setting, operations in sorted(effective.items())}}
        if service in source.get("publicAcls", {}):
            found[service]["publicAclGrantees"] = public_acl_grantees(source["publicAcls"][service])
    return found


def build(source: dict, measured: dict, generator: str, models: dict | None = None, provenance: str = "") -> dict:
    services = trusted_keys(source, measured)
    return {
        "_source": {
            "source": str(SOURCE.relative_to(REPO_ROOT)),
            "pages": source["_source"]["pages"],
            "measured": {service: entry["recorded"] for service, entry in sorted(measured.items())},
            "botocore": provenance,
            "generator": generator,
            "note": "Each service's trusted condition keys, as AWS spells them: pinned to a fixed value, one keeps a "
                    "resource policy that allows everyone from being public. `type` is the data type AWS gives the "
                    "key, absent for a key AWS documents none for; `fixedAccount` marks a key whose value may hold a "
                    "wildcard as long as the account ID is fixed. `accessPointPolicies` gives, by service, the "
                    "network origins whose access point is never public and the keys whose value naming a set of "
                    "access points leaves an access point policy public. `blockPublicAccess` gives, by service, the "
                    "URIs of the predefined groups a grant to which makes an ACL public (`publicAclGrantees`); by "
                    "setting, whether an access point's setting acts as its bucket's for a request made through it "
                    "(`passthrough`) and the calls the setting refuses, each with the ways it is refused: on the "
                    "resource the call is made on (`{}`) or in the scope the guide's sentence names, in its words, "
                    "and the message a call is refused with where AWS's emulator words it with a constant "
                    "(`messages`); and the calls said to return the effective permissions under a setting.",
        },
        "services": services,
        "accessPointPolicies": access_point_policies(source, services),
        "blockPublicAccess": block_public_access(source, models or {}),
    }


def without_provenance(rendered: str) -> dict:
    """A rendered file with the label of the botocore it was read from left out, which says where botocore was found
    (its checkout or its installed package) and not what the file holds."""
    document = json.loads(rendered)
    document.get("_source", {}).pop("botocore", None)
    return document


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="offline: the file is what its sources give")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    try:
        source = json.loads(SOURCE.read_text(encoding="utf-8"))
        data, provenance = resolve_botocore_data(None)
        models = {service: {client: load_model(data, model) for client, model in clients.items()}
                  for service, clients in MODELS.items()}
        fresh = render(build(source, MEASURED, generator_name(__file__), models, provenance))
        current = args.output.read_text(encoding="utf-8") if args.check else None
    except OSError as e:
        print(f"error: could not read a source ({e})", file=sys.stderr)
        return 2
    except (ValueError, KeyError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    if args.check:
        if without_provenance(current) != without_provenance(fresh):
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
