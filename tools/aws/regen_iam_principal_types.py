#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/iam-principal-types.json, the principal types a policy's Principal or NotPrincipal
may name, from tools/aws/sources/iam-principal-types.json.

The vendored source (fetch_iam_principal_types.py) copies the IAM User Guide's policy grammar rule for an entry of a
principal map with the types it names. This file takes those types in the grammar's order. A source naming none, or
one twice, is refused. It takes too each block of the grammar (`policyBlocks`), by its name, with the elements it names
and the values it allows where the grammar gives them: what a policy names its statements, principals and resources
under. A block naming no element, or an element two blocks name, is refused.

The source also copies each principal the guide's page on the Principal element says IAM resolves the ARN of to the
principal's unique id when the policy is saved, with the form it gives the principal in. This file gives the IAM
resource type of each (`resolvedOnSave`): the one whose ARN format, as the Service Reference gives it
(src/main/resources/aws/iam-action-resources.json), the form fits, refused unless it is the entity the page names. A
policy naming such a principal can be saved only if it exists, as S3 refuses a bucket policy naming a role that does
not ("Invalid principal in policy", recorded on AWS). The entity the guide's page on renaming a user says a policy
naming it follows to its new name or path must be one of them, or the source is refused.

It gives too the IAM resource type of each entity that page says a policy cannot name as a principal
(`neverPrincipals`): the type of IAM's ARN formats the entity is named, refused when IAM has no such type. S3 refuses a
bucket policy naming a group ("Invalid principal in policy", recorded on AWS).

And it gives the principal a CloudFront origin access identity is named by (`originAccessIdentity`), from the form the
CloudFront Developer Guide gives it in (`arn:aws:iam::cloudfront:user/CloudFront Origin Access Identity <origin access
identity ID>`): the ARN format of the one IAM resource type the form fits, its partition left a variable and each other
variable given the value the form gives it, the form's one placeholder (`<origin access identity ID>`) the variable of
the one resource type of the Service Reference (src/main/resources/aws/iam-request-resources.json) whose name and the
variable its format ends with it spells (CloudFront's `origin-access-identity`, `${Id}`). A form fitting other than one
IAM type, or with a placeholder other than one, or one spelling other than one resource type, is refused. S3 refuses a
bucket policy naming an identity CloudFront does not hold ("Invalid principal in policy", as AWS's evaluation suite's
check bucket-policy-rejects-an-origin-identity-that-does-not-exist asserts).

`--check` is offline: the file is what the vendored source, the IAM ARN formats and the Service Reference's resource
types give.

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
REQUEST_RESOURCES = REPO_ROOT / "src/main/resources/aws/iam-request-resources.json"
VARIABLE_RE = re.compile(r"\$\{\w+}")
NAMED_VARIABLE_RE = re.compile(r"\$\{(\w+)}")
# The variable an ARN format ends with, the resource's own.
LAST_VARIABLE_RE = re.compile(r"\$\{(\w+)}$")
PLACEHOLDER_RE = re.compile(r"<([^<>]+)>")


def principal_types(source: dict) -> list[str]:
    types = source["principalTypes"]["types"]
    if not types:
        raise ValueError(f"{SOURCE.name} names no principal type")
    if len(set(types)) != len(types):
        raise ValueError(f"{SOURCE.name} names a principal type twice: {types}")
    return list(types)


def policy_blocks(source: dict) -> dict[str, dict[str, list[str]]]:
    """Each block of the grammar, by its name, with the elements it names and the values it allows where it gives
    them."""
    blocks = {name: {field: block[field] for field in ("elements", "values") if field in block}
              for name, block in source["blocks"].items()}
    named = [element for block in blocks.values() for element in block["elements"]]
    if not blocks or not all(block["elements"] for block in blocks.values()) or len(set(named)) != len(named):
        raise ValueError(f"{SOURCE.name} gives no block, one naming no element, or an element two blocks name")
    return blocks


def fits(form: str, arn_format: str) -> bool:
    """Whether the ARN the page gives a principal in is one of `arn_format`, each variable any nonempty text."""
    return re.fullmatch(".+".join(re.escape(part) for part in VARIABLE_RE.split(arn_format)), form) is not None


def resolved_on_save(source: dict, formats: dict[str, list[str]]) -> list[str]:
    """The IAM resource type of each principal the source says IAM resolves the ARN of when a policy is saved: the one
    type of `formats`, IAM's ARN formats by type, the form the page gives the principal in fits, which must be the
    entity the page names."""
    types = []
    for entry in source["resolvedOnSave"]:
        if not entry.get("shown"):
            raise ValueError(f"{SOURCE.name} says IAM resolves an IAM {entry['entity']}'s ARN when a policy is saved "
                             "without saying what a policy shows once it is deleted")
        fitting = sorted(kind for kind, arns in formats.items() if any(fits(entry["principal"], arn) for arn in arns))
        if fitting != [entry["entity"]]:
            raise ValueError(f"{SOURCE.name} gives {entry['principal']} for an IAM {entry['entity']}, which the ARN "
                             f"format of IAM's {fitting or 'no type'} fits")
        types.append(entry["entity"])
    if not types:
        raise ValueError(f"{SOURCE.name} names no principal IAM resolves when a policy is saved")
    followed = source.get("renamed", {}).get("entity")
    if followed not in types:
        raise ValueError(f"{SOURCE.name} says a policy follows a renamed {followed or 'principal of no type'}, which "
                         "IAM does not resolve when a policy is saved")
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


def values(form: str, arn_format: str) -> dict[str, str]:
    """The value `form` gives each variable of `arn_format`, read as `fits` reads it, each variable any nonempty text,
    as short as the form allows."""
    found = re.fullmatch("(.+?)".join(re.escape(part) for part in VARIABLE_RE.split(arn_format)), form, re.DOTALL)
    return dict(zip(NAMED_VARIABLE_RE.findall(arn_format), found.groups())) if found else {}


def spelled_type(placeholder: str, resource_formats: dict[str, dict[str, str]]) -> tuple[str, str, str]:
    """The one resource type of the Service Reference whose name, its hyphens spaces, and the variable its format ends
    with spell `placeholder` (`origin access identity ID`): its namespace, its name and that variable."""
    spelled = []
    for namespace, types in resource_formats.items():
        for kind, arn_format in types.items():
            own = LAST_VARIABLE_RE.search(arn_format)
            if own and f"{kind.replace('-', ' ')} {own.group(1)}".lower() == placeholder.lower():
                spelled.append((namespace, kind, own.group(1)))
    if len(spelled) != 1:
        raise ValueError(f"{SOURCE.name} gives the placeholder <{placeholder}>, which {len(spelled)} resource types of "
                         f"the Service Reference spell, not one: {spelled}")
    return spelled[0]


def origin_access_identity(source: dict, formats: dict[str, list[str]],
                           resource_formats: dict[str, dict[str, str]]) -> dict:
    """The principal a CloudFront origin access identity is named by, from the form the source gives it in: the ARN
    format of the one IAM type of `formats` the form fits, the partition left a variable and each other variable given
    the form's value, the form's one placeholder the variable of the resource type it spells."""
    form = source["originAccessIdentity"]["principal"]
    placeholders = PLACEHOLDER_RE.findall(form)
    if len(placeholders) != 1:
        raise ValueError(f"{SOURCE.name} gives the principal of an origin access identity as {form}, with "
                         f"{len(placeholders)} placeholders, not one")
    namespace, kind, variable = spelled_type(placeholders[0], resource_formats)
    named = form.replace(f"<{placeholders[0]}>", "${" + variable + "}")
    fitting = sorted((iam_type, arn) for iam_type, arns in formats.items() for arn in arns if fits(named, arn))
    if len(fitting) != 1:
        raise ValueError(f"{SOURCE.name} gives the principal of an origin access identity as {form}, which the ARN "
                         f"formats of {len(fitting)} IAM types fit, not one")
    iam_type, arn_format = fitting[0]
    filling = values(named, arn_format)
    principal = NAMED_VARIABLE_RE.sub(lambda found: found.group(0) if found.group(1) == "Partition"
                                      else filling[found.group(1)], arn_format)
    return {"principal": principal, "id": variable, "type": iam_type, "of": f"{namespace}:{kind}"}


def build(source: dict, generator: str, formats: dict[str, list[str]],
          resource_formats: dict[str, dict[str, str]]) -> dict:
    return {
        "_source": {
            "source": str(SOURCE.relative_to(REPO_ROOT)),
            "pages": source["_source"]["pages"],
            "formats": str(ACTION_RESOURCES.relative_to(REPO_ROOT)),
            "resourceFormats": str(REQUEST_RESOURCES.relative_to(REPO_ROOT)),
            "generator": generator,
            "note": "The principal types a policy's Principal or NotPrincipal may name, in the order the IAM User "
                    "Guide's policy grammar gives them; each block of the grammar, with the elements it names and "
                    "the values it allows where it gives them; and the IAM resource type of each principal its page "
                    "on the Principal element says IAM resolves the ARN of when the policy is saved, and of each "
                    "entity it says a policy cannot name as a principal; and the principal a CloudFront origin access "
                    "identity is named by, as the CloudFront Developer Guide gives it, with the variable of its id.",
        },
        "principalTypes": principal_types(source),
        "policyBlocks": policy_blocks(source),
        "resolvedOnSave": resolved_on_save(source, formats),
        "neverPrincipals": never_principals(source, formats),
        "originAccessIdentity": origin_access_identity(source, formats, resource_formats),
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--check", action="store_true", help="offline: the file is what its source gives")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    try:
        source = json.loads(SOURCE.read_text(encoding="utf-8"))
        formats = json.loads(ACTION_RESOURCES.read_text(encoding="utf-8"))["resourceArnFormats"]
        resource_formats = json.loads(REQUEST_RESOURCES.read_text(encoding="utf-8"))["arnFormats"]
        fresh = render(build(source, generator_name(__file__), formats, resource_formats))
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
          f"when a policy is saved, {len(built['neverPrincipals'])} never a principal, the principal of an origin "
          f"access identity)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
