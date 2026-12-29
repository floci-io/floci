#!/usr/bin/env python3
"""Vendor FullAWSAccess, the policy AWS manages in every organization, into
src/main/resources/aws/organizations-full-aws-access.json, which FullAwsAccessPolicy reads.

- botocore's example of ListPolicies answers its id, name, description, type and ARN, the one policy `AwsManaged` there:

      {"Arn": "arn:aws:organizations::aws:policy/service_control_policy/p-FullAWSAccess", "AwsManaged": true,
       "Description": "Allows access to every operation", ...}

- The Organizations User Guide says what the policy of that name allows:

      AWS Organizations attaches an AWS managed SCP named FullAWSAccess to every root, OU and account when it's created.
      This policy allows all services and actions.

      https://docs.aws.amazon.com/organizations/latest/userguide/orgs_manage_policies_scps_evaluation.html

- and its page on the syntax of an SCP prints the statement that does, and the version every SCP has:

      The following example includes two statements as an array list inside one Statement element. The first statement
      allows all actions, while the second denies any EC2 actions.
      Every SCP must include a Version element with the value "2012-10-17".

      https://docs.aws.amazon.com/organizations/latest/userguide/orgs_manage_policies_scps_syntax.html

A page that no longer gives what is read of it is refused. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_organizations_full_aws_access.py           # rewrite the vendored file
    python3 tools/aws/fetch_organizations_full_aws_access.py --verify  # online: the file still says what AWS does
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url, text

GUIDE = "https://docs.aws.amazon.com/organizations/latest/userguide/"
EVALUATION = GUIDE + "orgs_manage_policies_scps_evaluation.html"
SYNTAX = GUIDE + "orgs_manage_policies_scps_syntax.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
REQUIREMENTS = REPO_ROOT / "tools/aws/requirements.txt"
OUTPUT = REPO_ROOT / "src/main/resources/aws/organizations-full-aws-access.json"
FIELDS = ("policy", "document")

MANAGED_RE = re.compile(r"AWS Organizations attaches an AWS managed SCP named (?P<name>\w+) to every root, OU and "
                        r"account when it's created\. This policy allows all services and actions\.")
STATEMENTS_RE = re.compile(r"The first statement allows all actions,.*?<pre\b[^>]*>(?P<pre>.*?)</pre>", re.S)
VERSION_RE = re.compile(r'Every SCP must include a Version element with the value "(?P<version>[\d-]+)"')


def examples_url() -> str:
    """botocore's examples of Organizations requests, at the version tools/aws/requirements.txt pins."""
    version = re.search(r"^botocore==(\S+)$", REQUIREMENTS.read_text(encoding="utf-8"), re.M).group(1)
    return (f"https://raw.githubusercontent.com/boto/botocore/{version}/botocore/data/organizations/2016-11-28/"
            f"examples-1.json")


def managed_policy(examples: str, url: str) -> dict[str, str]:
    """The one policy AWS manages among those botocore's example of ListPolicies answers."""
    managed = [policy for example in json.loads(examples)["examples"].get("ListPolicies", [])
               for policy in example.get("output", {}).get("Policies", []) if policy.get("AwsManaged")]
    if len(managed) != 1:
        raise ValueError(f"{url} answers ListPolicies with {len(managed)} policies AWS manages, not one")
    return {name: value for name, value in managed[0].items() if name != "AwsManaged"}


def full_access(page: str) -> dict:
    """The policy the guide's page on the syntax of an SCP gives for allowing all actions."""
    printed = STATEMENTS_RE.search(page)
    version = VERSION_RE.search(re.sub(r" (?=[.,])", "", text(page)))
    if printed is None or version is None:
        raise ValueError(f"{SYNTAX} no longer prints a statement allowing all actions, or the version of an SCP")
    try:
        statements = json.loads("{" + text(printed.group("pre")) + "}")["Statement"]
    except (ValueError, KeyError) as e:
        raise ValueError(f"{SYNTAX} no longer prints a list of statements after 'The first statement allows all "
                         f"actions'") from e
    if not isinstance(statements, list) or len(statements) != 2 or statements[0].get("Effect") != "Allow":
        raise ValueError(f"{SYNTAX} prints {statements}, not two statements whose first allows")
    return {"Version": version.group("version"), "Statement": statements[:1]}


def build(fetch) -> dict:
    policy = managed_policy(fetch(examples_url()), examples_url())
    said = MANAGED_RE.search(text(fetch(EVALUATION)))
    if said is None or said.group("name") != policy["Name"]:
        raise ValueError(f"{EVALUATION} no longer says the policy {policy['Name']} allows all services and actions")
    return {
        "_source": {
            "pages": [examples_url(), EVALUATION, SYNTAX],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The policy AWS manages in every organization: `policy`, as botocore's example of ListPolicies "
                    "answers it, and `document`, the statement the guide prints for allowing all actions, which it says "
                    "this policy does, with the version it gives every SCP.",
        },
        "policy": policy,
        "document": full_access(fetch(SYNTAX)),
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, (examples_url(), EVALUATION, SYNTAX), FIELDS, fetch,
                                build, "the Organizations guide and botocore's examples", None,
                                lambda built: built["policy"]["Id"])


if __name__ == "__main__":
    sys.exit(main())
