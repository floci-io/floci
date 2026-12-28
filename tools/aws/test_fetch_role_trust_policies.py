"""Tests for fetch_role_trust_policies.py, offline, on pages in the documentation's layout."""
from __future__ import annotations

import html
import json

import pytest

import fetch_role_trust_policies as f

LINKED = {"Statement": [{"Action": ["sts:AssumeRole"], "Principal": {"Service": ["lex.amazonaws.com"]}}]}
TRUSTING = {"Statement": [{"Effect": "Allow", "Principal": {"AWS": "arn:aws:iam::111122223333:root"},
                           "Action": "sts:AssumeRole", "Condition": {}}]}
SAML = {"Statement": {"Effect": "Allow", "Principal": {"Federated": "arn:aws:iam::111122223333:saml-provider/P"}}}
PROVIDER = "arn:aws:iam::*:saml-provider/AWSSSO_*_DO_NOT_DELETE"
READS = {"Statement": [{"Action": ["iam:GetSAMLProvider"], "Resource": PROVIDER},
                       {"Action": ["iam:GetRole"], "Resource": "*"}]}


def block(code: object) -> str:
    return f"<pre class=\"programlisting\"><code>{html.escape(code if isinstance(code, str) else json.dumps(code))}" \
           "</code></pre>"


PAGES = {
    f.SERVICE_LINKED: block("aws iam create-service-linked-role \\\n    --aws-service-name lex.amazonaws.com")
    + block({"Role": {"AssumeRolePolicyDocument": LINKED}}),
    f.CREATE_ACCOUNT: "<p>The name of an IAM role. This role trusts the management account, allowing users in the "
                      "management account to assume the role. It has administrator permissions.</p>",
    f.MANAGEMENT_ACCOUNT: block({"Statement": [{"Principal": {"Service": "s"}}]}) + block(TRUSTING),
    f.IDENTITY_CENTER: block(READS),
    **{url: block(SAML) for url in f.SAML.values()},
    f.ASSUME_WITH_SAML: "<p>AssumeRoleWithSAML will not work on AWS IAM Identity Center managed roles. These "
                        "roles' names start with <code>AWSReservedSSO_</code>.</p><p>Other</p>",
}


def build(**changed) -> dict:
    pages = {**PAGES, **{getattr(f, name): page for name, page in changed.items()}}
    return f.build(pages.__getitem__)


def test_each_policy_is_copied_as_its_page_prints_it():
    built = build()
    assert (built["serviceLinked"]["service"], built["serviceLinked"]["policy"]) == ("lex.amazonaws.com", LINKED)
    assert built["managementAccount"]["policy"] == TRUSTING
    assert built["managementAccount"]["says"] == ("This role trusts the management account, allowing users in the "
                                                  "management account to assume the role.")
    saml = built["samlProviders"]
    assert saml["provider"] == PROVIDER
    assert [(entry["partition"], entry["policy"]) for entry in saml["policies"]] == [("aws", SAML), ("aws-cn", SAML)]
    roles = built["identityCenterRoles"]
    assert roles["namePrefix"] == "AWSReservedSSO_"
    assert roles["says"].startswith("AssumeRoleWithSAML will not work on")


@pytest.mark.parametrize("page, message", [
    ("SERVICE_LINKED", "gives 0 of the role a create-service-linked-role made"),
    ("CREATE_ACCOUNT", "gives 0 of whom a new account's role trusts"),
    ("MANAGEMENT_ACCOUNT", "gives 0 of the policy trusting a management account"),
    ("IDENTITY_CENTER", "gives 0 of its SAML provider"),
    ("ASSUME_WITH_SAML", "gives 0 of the roles it does not work on"),
])
def test_a_page_that_no_longer_prints_it_is_refused(page, message):
    with pytest.raises(ValueError, match=message):
        build(**{page: "<p>Reworked</p>"})


def test_a_page_printing_two_policies_is_refused():
    other = {"Statement": [{**TRUSTING["Statement"][0], "Principal": {"AWS": "arn:aws:iam::444455556666:root"}}]}
    with pytest.raises(ValueError, match="gives 2 of the policy trusting"):
        build(MANAGEMENT_ACCOUNT=block(TRUSTING) + block(other))
