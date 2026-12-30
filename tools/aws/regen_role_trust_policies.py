#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/role-trust-policies.json, the trust policy of each role AWS creates itself, from
tools/aws/sources/role-trust-policies.json.

The vendored source (fetch_role_trust_policies.py) copies the policies AWS's documentation prints for an example
role. The table holds each with the example's own values named for what they are, for a role's own to be written
there:
- `serviceLinked`: `{service}`, the service principal, where the policy holds the one the example's command names;
- `managementAccount`: `{account}`, the ARN of the management account's root, where it holds an account's root ARN.
  An empty Condition, which conditions nothing, is left out;
- `samlProvider`: `{provider}`, the ARN of the SAML provider, and `{audience}`, the URL the provider's assertions are
  sent to, `SAML:aud`. The policies of the partitions are the same one with both named, which is checked.
`audiences` gives that URL in each partition whose guide prints the policy, its Region `{region}`, and
`identityCenterProvider` the name of IAM Identity Center's provider, `{id}` where the guide has a wildcard.
`identityCenterRolePrefix` is how the names of the roles it creates start.

A policy holding no value to name is refused, so none is written for the example's own. Nothing here is written by
hand: the statements are AWS's own. `--check` is offline: the file is what the vendored source gives.

Run from anywhere in the repo:
    python3 tools/aws/regen_role_trust_policies.py          # rewrite the generated file
    python3 tools/aws/regen_role_trust_policies.py --check  # offline: the file is what its source gives
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

from request_shapes import REPO_ROOT, generator_name, render

OUTPUT = REPO_ROOT / "src/main/resources/aws/role-trust-policies.json"
SOURCE = REPO_ROOT / "tools/aws/sources/role-trust-policies.json"

ROOT_RE = re.compile(r"arn:[\w-]+:iam::\d{12}:root")
PROVIDER_RE = re.compile(r"arn:[\w-]+:iam::\d{12}:saml-provider/.+")
IDENTITY_CENTER_RE = re.compile(r"arn:[\w-]+:iam::\*:saml-provider/(?P<name>[^*]+\*[^*]*)")
# How the guides write the Region of a URL, for the reader to fill.
REGION = "region-code"


def named(document: object, values: dict[str, object]) -> tuple[object, set[str]]:
    """A document with each string a pattern or a value of `values` is whole replaced by its name in braces, and the
    names written."""
    if isinstance(document, dict):
        read = {key: named(value, values) for key, value in document.items()}
        return ({key: value for key, (value, _) in read.items()},
                set().union(*(names for _, names in read.values())))
    if isinstance(document, list):
        items = [named(value, values) for value in document]
        return [value for value, _ in items], set().union(*(names for _, names in items))
    for name, value in values.items():
        if document == value or isinstance(value, re.Pattern) and value.fullmatch(document):
            return "{" + name + "}", {name}
    return document, set()


def template(page: str, policy: dict, values: dict[str, object]) -> dict:
    """The policy of a page with the example's own values named; refused when it does not hold every one."""
    written, names = named(policy, values)
    if names != set(values):
        raise ValueError(f"{page}: the policy holds no {', '.join(sorted(set(values) - names))}")
    return written


def without_empty_conditions(policy: dict) -> dict:
    return {**policy, "Statement": [{element: value for element, value in statement.items()
                                     if element != "Condition" or value} for statement in policy["Statement"]]}


def audience(policy: dict) -> str:
    """The one `SAML:aud` a policy's statement requires."""
    return policy["Statement"]["Condition"]["StringEquals"]["SAML:aud"]


def saml_provider(source: dict) -> tuple[dict, dict[str, str]]:
    """The trust policy of a role for a SAML provider, the same in every partition, and each partition's audience."""
    audiences, written = {}, []
    for entry in source["policies"]:
        given = audience(entry["policy"])
        audiences[entry["partition"]] = given.replace(REGION, "{region}")
        written.append(template(entry["page"], entry["policy"], {"provider": PROVIDER_RE, "audience": given}))
    if any(other != written[0] for other in written[1:]):
        raise ValueError("the partitions' guides print different trust policies for a SAML provider's role")
    return written[0], dict(sorted(audiences.items()))


def build(source: dict, generator: str) -> dict:
    linked, management, saml = source["serviceLinked"], source["managementAccount"], source["samlProviders"]
    provider = IDENTITY_CENTER_RE.fullmatch(saml["provider"])
    if provider is None:
        raise ValueError(f"{saml['page']}: '{saml['provider']}' names no SAML provider with one wildcard")
    policy, audiences = saml_provider(saml)
    return {
        "_source": {
            "source": str(SOURCE.relative_to(REPO_ROOT)),
            "pages": source["_source"]["pages"],
            "generator": generator,
            "note": "The trust policy of each role AWS creates itself, as AWS's documentation prints it for an "
                    "example, the example's own values named in braces for a role's own to be written there. "
                    "`audiences` gives the `{audience}` of a SAML provider's role in each partition whose guide "
                    "prints one, "
                    "`identityCenterProvider` the name of IAM Identity Center's provider, `{id}` where the guide has "
                    "a wildcard, and `identityCenterRolePrefix` how the names of its roles start.",
        },
        "policies": {
            "serviceLinked": template(linked["page"], linked["policy"], {"service": linked["service"]}),
            "managementAccount": without_empty_conditions(
                template(management["page"], management["policy"], {"account": ROOT_RE})),
            "samlProvider": policy,
        },
        "audiences": audiences,
        "identityCenterProvider": provider.group("name").replace("*", "{id}"),
        "identityCenterRolePrefix": source["identityCenterRoles"]["namePrefix"],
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
    except (ValueError, KeyError, TypeError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    if args.check:
        if current != fresh:
            print(f"error: {args.output} is not what its source gives; run make role-trust-policies-sync",
                  file=sys.stderr)
            return 1
        print(f"{args.output.name}: matches the vendored pages")
        return 0
    args.output.write_text(fresh, encoding="utf-8")
    shown = args.output.relative_to(REPO_ROOT) if args.output.is_relative_to(REPO_ROOT) else args.output
    print(f"wrote {shown}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
