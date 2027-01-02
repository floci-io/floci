#!/usr/bin/env python3
"""Vendor FullAWSAccess, the policy AWS manages in every organization, and every other policy AWS manages there, into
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

- The API Reference's examples of ListPolicies answer every policy AWS manages (`managed`), one example for each
  policy type, the one of resource control policies printed without the commas between its members:

      {"AwsManaged":true, "Description":"Allows access to every resource" "Type":"RESOURCE_CONTROL_POLICY"
       "Id":"p-RCPFullAWSAccess", ...}

      https://docs.aws.amazon.com/organizations/latest/APIReference/API_ListPolicies.html

- and the guide's page on how resource control policies are evaluated says what becomes of one of them:

      The RCPFullAWSAccess policy is an AWS managed policy. It is automatically attached to the organization root,
      every OU, and every account in your organization, when you enable resource control policies (RCPs). You cannot
      detach this policy.

      https://docs.aws.amazon.com/organizations/latest/userguide/orgs_manage_policies_rcps_evaluation.html

  The policy it names is vendored by id, among those attached when their type is enabled (`attached_on_enable`) and
  as the one that cannot be detached (`not_detachable`). No page prints its document, so none is vendored for it.

- The guide's page on disabling a policy type says what becomes of every policy of that type, and which policy every
  entity has again when SCPs are enabled again, vendored by id among those attached when their type is enabled:

      When you disable a policy type, all policies of the specified type are automatically detached from all entities
      in the organization root. The policies are not deleted.
      (Service control policy type only) If you re-enable the SCP policy type later, all entities in the organization
      root are initially attached to only the default FullAWSAccess SCP.

      https://docs.aws.amazon.com/organizations/latest/userguide/disable-policy-type.html

A page that no longer gives what is read of it is refused. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_organizations_full_aws_access.py           # rewrite the vendored file
    python3 tools/aws/fetch_organizations_full_aws_access.py --verify  # online: the file still says what AWS does
"""
from __future__ import annotations

import html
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
RCP_EVALUATION = GUIDE + "orgs_manage_policies_rcps_evaluation.html"
DISABLE = GUIDE + "disable-policy-type.html"
LIST_POLICIES = "https://docs.aws.amazon.com/organizations/latest/APIReference/API_ListPolicies.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
REQUIREMENTS = REPO_ROOT / "tools/aws/requirements.txt"
OUTPUT = REPO_ROOT / "src/main/resources/aws/organizations-full-aws-access.json"
FIELDS = ("policy", "document", "managed", "attached_on_enable", "not_detachable")

MANAGED_RE = re.compile(r"AWS Organizations attaches an AWS managed SCP named (?P<name>\w+) to every root, OU and "
                        r"account when it's created\. This policy allows all services and actions\.")
STATEMENTS_RE = re.compile(r"The first statement allows all actions,.*?<pre\b[^>]*>(?P<pre>.*?)</pre>", re.S)
VERSION_RE = re.compile(r'Every SCP must include a Version element with the value "(?P<version>[\d-]+)"')
PRE_RE = re.compile(r"<pre\b[^>]*>(?P<pre>.*?)</pre>", re.S)
OBJECT_RE = re.compile(r"\{(?P<body>[^{}]*)\}")
MEMBER_RE = re.compile(r'"(?P<name>\w+)"\s*:\s*(?:"(?P<text>[^"]*)"|(?P<flag>true|false))')
RCP_ATTACHED_RE = re.compile(r"The (?P<name>\w+) policy is an AWS managed policy\. It is automatically attached to "
                             r"the organization root, every OU, and every account in your organization, when you "
                             r"enable resource control policies \(RCPs\)\. You cannot detach this policy\.")
DETACHED_RE = re.compile(r"When you disable a policy type, all policies of the specified type are automatically "
                         r"detached from all entities in the organization root\. The policies are not deleted\.")
REENABLED_RE = re.compile(r"If you re-enable the SCP policy type later, all entities in the organization root are "
                          r"initially attached to only the default (?P<name>\w+) SCP\.")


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


def managed_policies(page: str, summary: tuple[str, ...]) -> list[dict[str, str]]:
    """Every policy AWS manages that the API Reference's examples of ListPolicies answer, by id, with the `summary`
    members botocore's example answers of one, read member by member since the page prints one of them without the
    commas between its members."""
    found: dict[str, dict[str, str]] = {}
    for pre in PRE_RE.finditer(page):
        for listed in OBJECT_RE.finditer(html.unescape(re.sub(r"<[^>]+>", "", pre.group("pre")))):
            members = {m.group("name"): m.group("text") if m.group("text") is not None else m.group("flag")
                       for m in MEMBER_RE.finditer(listed.group("body"))}
            if members.get("AwsManaged") != "true":
                continue
            if any(not members.get(name) for name in summary):
                raise ValueError(f"{LIST_POLICIES} answers a policy AWS manages without each of {', '.join(summary)}")
            found[members["Id"]] = {name: members[name] for name in summary}
    if not found:
        raise ValueError(f"{LIST_POLICIES} answers ListPolicies with no policy AWS manages")
    return [found[policy_id] for policy_id in sorted(found)]


def build(fetch) -> dict:
    policy = managed_policy(fetch(examples_url()), examples_url())
    said = MANAGED_RE.search(text(fetch(EVALUATION)))
    if said is None or said.group("name") != policy["Name"]:
        raise ValueError(f"{EVALUATION} no longer says the policy {policy['Name']} allows all services and actions")
    managed = managed_policies(fetch(LIST_POLICIES), tuple(sorted(policy)))
    attached = RCP_ATTACHED_RE.search(text(fetch(RCP_EVALUATION)))
    named = [listed["Id"] for listed in managed if attached is not None and listed["Name"] == attached.group("name")]
    if not named:
        raise ValueError(f"{RCP_EVALUATION} no longer says a policy {LIST_POLICIES} answers is attached to every root, "
                         f"OU and account when resource control policies are enabled, and cannot be detached")
    disable = text(fetch(DISABLE))
    if DETACHED_RE.search(disable) is None:
        raise ValueError(f"{DISABLE} no longer says disabling a policy type detaches every policy of that type")
    reenabled = REENABLED_RE.search(disable)
    if reenabled is None or reenabled.group("name") != policy["Name"]:
        raise ValueError(f"{DISABLE} no longer says every entity is attached to {policy['Name']} when SCPs are "
                         f"enabled again")
    return {
        "_source": {
            "pages": [examples_url(), EVALUATION, SYNTAX, LIST_POLICIES, RCP_EVALUATION, DISABLE],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The policy AWS manages in every organization: `policy`, as botocore's example of ListPolicies "
                    "answers it, and `document`, the statement the guide prints for allowing all actions, which it says "
                    "this policy does, with the version it gives every SCP; `managed`, every policy AWS manages as the "
                    "API Reference's examples of ListPolicies answer it; `attached_on_enable`, the ids of those the "
                    "guide says the root, every OU and every account have when their type is enabled, and "
                    "`not_detachable`, of those it says cannot be detached, whose document no page prints. The guide "
                    "also says disabling a policy type detaches every policy of that type.",
        },
        "policy": policy,
        "document": full_access(fetch(SYNTAX)),
        "managed": managed,
        "attached_on_enable": sorted({policy["Id"], *named}),
        "not_detachable": named,
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT,
                                (examples_url(), EVALUATION, SYNTAX, LIST_POLICIES, RCP_EVALUATION, DISABLE), FIELDS,
                                fetch,
                                build, "the Organizations guide, its API Reference and botocore's examples", None,
                                lambda built: ", ".join(listed["Id"] for listed in built["managed"]))


if __name__ == "__main__":
    sys.exit(main())
