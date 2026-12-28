#!/usr/bin/env python3
"""Vendor the trust policies of the roles AWS creates itself, as AWS's documentation prints them, into
tools/aws/sources/role-trust-policies.json, the source of the role trust policy table.

- A service-linked role's (`serviceLinked`): the AWS CLI reference prints what IAM answers a
  create-service-linked-role, the role with its trust policy, for the service the command names.

      https://docs.aws.amazon.com/cli/latest/reference/iam/create-service-linked-role.html

- The role AWS Organizations creates in a new member account (`managementAccount`): the CreateAccount API reference
  says "This role trusts the management account, allowing users in the management account to assume the role", and the
  AWS Control Tower user guide prints the trust policy of a role a member account trusts its management account with.

      https://docs.aws.amazon.com/organizations/latest/APIReference/API_CreateAccount.html
      https://docs.aws.amazon.com/controltower/latest/userguide/enroll-manually.html

- The role IAM Identity Center creates for a permission set: the policy its user guide prints for managing the
  permission sets of an account reads the SAML provider the role trusts, `AWSSSO_*_DO_NOT_DELETE`, and the IAM user
  guide of a partition prints the trust policy of a role for a SAML provider (`samlProviders`). The STS API reference
  says how such a role is named, and that AssumeRoleWithSAML does not work on it (`identityCenterRoles`).

      https://docs.aws.amazon.com/singlesignon/latest/userguide/iam-auth-access-using-id-policies.html
      https://docs.aws.amazon.com/IAM/latest/UserGuide/id_roles_create_for-idp_saml.html
      https://docs.amazonaws.cn/en_us/IAM/latest/UserGuide/id_roles_create_for-idp_saml.html
      https://docs.aws.amazon.com/STS/latest/APIReference/API_AssumeRoleWithSAML.html

Each is copied as it stands: a policy as the JSON it is, a sentence as its text reads. A page that no longer prints
what is read of it is refused. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_role_trust_policies.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_role_trust_policies.py --verify  # online: the file still says what they do
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url, text
from fetch_sns_source_keys import code_text

DOCS = "https://docs.aws.amazon.com/"
SERVICE_LINKED = DOCS + "cli/latest/reference/iam/create-service-linked-role.html"
CREATE_ACCOUNT = DOCS + "organizations/latest/APIReference/API_CreateAccount.html"
MANAGEMENT_ACCOUNT = DOCS + "controltower/latest/userguide/enroll-manually.html"
IDENTITY_CENTER = DOCS + "singlesignon/latest/userguide/iam-auth-access-using-id-policies.html"
SAML_PAGE = "IAM/latest/UserGuide/id_roles_create_for-idp_saml.html"
SAML = {"aws": DOCS + SAML_PAGE, "aws-cn": "https://docs.amazonaws.cn/en_us/" + SAML_PAGE}
ASSUME_WITH_SAML = DOCS + "STS/latest/APIReference/API_AssumeRoleWithSAML.html"
PAGES = (SERVICE_LINKED, CREATE_ACCOUNT, MANAGEMENT_ACCOUNT, IDENTITY_CENTER, *SAML.values(), ASSUME_WITH_SAML)
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/role-trust-policies.json"
# What --verify compares, the file's date aside.
FIELDS = ("serviceLinked", "managementAccount", "samlProviders", "identityCenterRoles")

CODE_BLOCK_RE = re.compile(r"<pre\b[^>]*>(.*?)</pre>", re.S)
COMMAND_RE = re.compile(r"^aws iam create-service-linked-role\b.*?--aws-service-name (?P<service>\S+)", re.S)
TRUSTS_RE = re.compile(r"This role trusts the management account, [^.]+\.")
MANAGED_RE = re.compile(r"AssumeRoleWithSAML will not work on AWS IAM Identity Center managed roles\. "
                        r"These roles' names start with (?P<prefix>\w+_) ?\.")


def blocks(page: str) -> list[str]:
    """Each code block of a page, as its text reads."""
    return [code_text(block) for block in CODE_BLOCK_RE.findall(page)]


def documents(page: str) -> list[dict]:
    """Each code block of a page that is a JSON object."""
    found = []
    for block in blocks(page):
        try:
            document = json.loads(block)
        except json.JSONDecodeError:
            continue
        if isinstance(document, dict):
            found.append(document)
    return found


def statements(policy: dict) -> list[dict]:
    """The statements of a policy, which holds one or a list of them."""
    given = policy.get("Statement") or []
    return given if isinstance(given, list) else [given]


def only(url: str, found: list, what: str):
    """The one thing a page was read for; refused when it gives none, or several that differ."""
    if not found or any(other != found[0] for other in found[1:]):
        raise ValueError(f"{url} gives {len(found)} of {what}, not one: its layout changed")
    return found[0]


def service_linked(page: str) -> dict:
    """The service a create-service-linked-role command names, with the trust policy of the role its output prints."""
    read = blocks(page)
    found = []
    for command, output in zip(read, read[1:]):
        named = COMMAND_RE.match(command)
        if named:
            found.append({"service": named.group("service"),
                          "policy": json.loads(output)["Role"]["AssumeRolePolicyDocument"]})
    return {"page": SERVICE_LINKED, **only(SERVICE_LINKED, found, "the role a create-service-linked-role made")}


def management_account(reference: str, page: str) -> dict:
    """The sentence saying whom the role of a new member account trusts, with the policy trusting that account."""
    says = only(CREATE_ACCOUNT, TRUSTS_RE.findall(text(reference)), "whom a new account's role trusts")
    policy = only(MANAGEMENT_ACCOUNT, [document for document in documents(page) if any(
        "AWS" in (statement.get("Principal") or {}) for statement in statements(document))],
        "the policy trusting a management account")
    return {"page": MANAGEMENT_ACCOUNT, "saysPage": CREATE_ACCOUNT, "says": says, "policy": policy}


def saml_providers(fetch) -> dict:
    """The provider Identity Center's roles trust, and what each partition's roles for a SAML provider do."""
    providers = [statement["Resource"] for document in documents(fetch(IDENTITY_CENTER))
                 for statement in statements(document) if "iam:GetSAMLProvider" in statement.get("Action", [])]
    policies = [{"partition": partition, "page": url, "policy": only(url, [
        document for document in documents(fetch(url)) if any(
            "Federated" in (statement.get("Principal") or {}) for statement in statements(document))],
        "the trust policy of a role for a SAML provider")} for partition, url in SAML.items()]
    return {"page": IDENTITY_CENTER, "provider": only(IDENTITY_CENTER, providers, "its SAML provider"),
            "policies": policies}


def identity_center_roles(page: str) -> dict:
    """The sentences saying AssumeRoleWithSAML does not work on Identity Center's roles, with how their names start."""
    found = [(said.group(0), said.group("prefix")) for said in MANAGED_RE.finditer(text(page))]
    says, prefix = only(ASSUME_WITH_SAML, found, "the roles it does not work on")
    return {"page": ASSUME_WITH_SAML, "says": says, "namePrefix": prefix}


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The trust policy of each role AWS creates itself, as AWS's documentation prints it, copied as it "
                    "stands: a service-linked role's, with the service the example is of; that of a role trusting an "
                    "organization's management account, with the sentence saying AWS Organizations' own role trusts "
                    "it; and that of a role for a SAML provider in each partition whose guide prints one, with "
                    "IAM Identity Center's provider and the sentences naming its roles.",
        },
        "serviceLinked": service_linked(fetch(SERVICE_LINKED)),
        "managementAccount": management_account(fetch(CREATE_ACCOUNT), fetch(MANAGEMENT_ACCOUNT)),
        "samlProviders": saml_providers(fetch),
        "identityCenterRoles": identity_center_roles(fetch(ASSUME_WITH_SAML)),
    }


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "AWS's documentation of the roles it creates", "role-trust-policies-sync",
                                lambda built: f"{2 + len(built['samlProviders']['policies'])} policies")


if __name__ == "__main__":
    sys.exit(main())
