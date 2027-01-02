#!/usr/bin/env python3
"""Tests for fetch_cognito_guide.py, on pages in the Amazon Cognito Developer Guide's markup and checks in the form of
AWS's evaluation suite."""
from __future__ import annotations

import json

import pytest

import fetch_cognito_guide as f

ROLES = f.GUIDE + "iam-roles.html"
FLOW = f.GUIDE + "authentication-flow.html"
TROUBLE = f.GUIDE + "troubleshooting.html"
EXAMPLE = f.GUIDE + "getting-started-identity-pools-application.html"
POLICY = {"Version": "2012-10-17", "Statement": [
    {"Effect": "Allow", "Action": ["s3:*", "sagemaker:InvokeEndpoint", "sdb:*"], "Resource": ["*"]}]}
ROLES_PAGE = (
    '<h2 id="access-policies">Access policies</h2>'
    "<p>The scope-down policy adds an Inline session policy and an AWS managed session policy to the IAM policies that "
    "you apply to your unauthenticated role.</p>"
    '<h3 id="access-policies-inline-policy">Inline policy</h3>'
    f"<p>{f.INLINE} For an overview, see the list.</p><pre><code>{json.dumps(POLICY, indent=4)}</code></pre>"
    f"<p>{f.EXCEPT}</p><pre><code>\"sumerian:View*\",\n    \"sdb:*\"</code></pre>"
    f"<p>{f.MANAGED} This policy limits the scope of unauthenticated users\u2019 permissions with the policy "
    "<code>GuestPolicy</code>.</p>")
FLOW_PAGE = (
    '<h2 id="authentication-flow-operations">Operations</h2>'
    "<p>The GetCredentialsForIdentity API can be called after you establish an identity ID. This operation is "
    "functionally equivalent to calling GetOpenIdToken, then AssumeRoleWithWebIdentity.</p>"
    "<p>The response to a GetOpenIdToken API request is a token that Amazon Cognito generates. You can submit this "
    "token as the WebIdentityToken parameter in an AssumeRoleWithWebIdentity request.</p>"
    "<p>The response to a GetOpenIdTokenForDeveloperIdentity API request is a token that Amazon Cognito generates. You "
    "can submit this token as the WebIdentityToken parameter in an AssumeRoleWithWebIdentity request.</p>")
TROUBLE_PAGE = (
    "<p>The role's trust policy must allow the <code>sts:AssumeRoleWithWebIdentity</code> action for the "
    "cognito-identity.amazonaws.com principal, with the aud condition set to your identity pool ID.</p>")
EXAMPLE_PAGE = (
    "<p>AssumeRoleWithWebIdentity() - Your app calls AWS STS directly to exchange the Amazon Cognito OpenID token for "
    "temporary AWS credentials</p>"
    '<pre>POST sts:AssumeRoleWithWebIdentity\n{\n  "RoleArn": "arn:aws:iam::111122223333:role/Unauth",\n'
    '  "WebIdentityToken": "eyJ......"\n}</pre>'
    "<p>AssumeRoleWithWebIdentity() - Your app calls AWS STS directly to exchange the Amazon Cognito OpenID token for "
    "temporary AWS credentials</p>"
    '<pre>POST sts:AssumeRoleWithWebIdentity\n{\n  "RoleArn": "arn:aws:iam::111122223333:role/Auth",\n'
    '  "WebIdentityToken": "eyJ......",\n  "RoleSessionName": "IdentitySession"\n}</pre>')
PAGES = {ROLES: ROLES_PAGE, FLOW: FLOW_PAGE, TROUBLE: TROUBLE_PAGE, EXAMPLE: EXAMPLE_PAGE}
CHECK = (
    '_SESSION = "IdentitySession"\n'
    "def run(ctx):\n"
    "    vended = ctx.client('cognito-identity').get_credentials_for_identity(IdentityId='x')\n"
    "    caller = ctx.sts.get_caller_identity()\n"
    "    assert caller['Arn'].endswith(f':assumed-role/{ctx.role}/{_SESSION}')\n")
SUITE = ("0" * 40, {"behavioral/cognito-identity__sts/check_session.py": CHECK})


def test_the_session_and_the_guests_policies_are_what_the_guide_and_the_suite_say():
    built = f.build(PAGES, SUITE)

    assert built["identitySession"] == {
        "principal": "cognito-identity.amazonaws.com", "action": "sts:AssumeRoleWithWebIdentity",
        "operation": "GetCredentialsForIdentity", "members": ["RoleArn", "WebIdentityToken", "RoleSessionName"],
        "examples": [{"RoleArn": "arn:aws:iam::111122223333:role/Unauth", "WebIdentityToken": "eyJ......"},
                     {"RoleArn": "arn:aws:iam::111122223333:role/Auth", "WebIdentityToken": "eyJ......",
                      "RoleSessionName": "IdentitySession"}],
        "token": "WebIdentityToken", "sessionName": {"member": "RoleSessionName", "value": "IdentitySession"},
        "sessionPolicies": {"inlinePolicy": "Inline session policy", "managedPolicy": "managed session policy"}}
    assert built["guestSessionPolicy"] == {"inlinePolicy": POLICY, "exceptInOtherRegions": ["sumerian:View*", "sdb:*"],
                                           "managedPolicy": "GuestPolicy"}
    assert built["_source"]["checks"] == ["behavioral/cognito-identity__sts/check_session.py"]
    assert {"statements", "lists", "blocks", "tables"} == set(built["corpus"])


def test_a_check_is_one_of_the_operation_and_the_names_it_formats_last():
    assert f.method("GetCredentialsForIdentity") == "get_credentials_for_identity"
    assert f.compared_names(CHECK) == {"IdentitySession"}
    assert f.compared_names('_A = "a"\n_B = "b"\nx = f"{_A}/z"\ny = f"{_B}"\n') == {"b"}


@pytest.mark.parametrize("page, said, reworded", [
    (TROUBLE, "must allow the <code>sts:AssumeRoleWithWebIdentity</code> action for the", "allows"),
    (FLOW, "functionally equivalent to calling GetOpenIdToken, then AssumeRoleWithWebIdentity.",
     "the same as GetOpenIdToken."),
    (FLOW, "submit this token as the WebIdentityToken parameter in an AssumeRoleWithWebIdentity request.</p><p>The "
           "response to a GetOpenIdTokenForDeveloperIdentity", "pass it on.</p><p>The response to a "
                                                                "GetOpenIdTokenForDeveloperIdentity"),
    (ROLES, "adds an Inline session policy and an AWS managed session policy", "adds session policies"),
    (ROLES, "with the policy <code>GuestPolicy</code>.", "with a policy."),
    (EXAMPLE, "POST sts:AssumeRoleWithWebIdentity\n{\n  \"RoleArn\": \"arn:aws:iam::111122223333:role/Auth\"",
     "POST sts:AssumeRole\n{\n  \"RoleArn\": \"arn:aws:iam::111122223333:role/Auth\""),
])
def test_a_guide_wording_any_of_it_otherwise_is_refused(page, said, reworded):
    assert said in PAGES[page]
    with pytest.raises(ValueError):
        f.build({**PAGES, page: PAGES[page].replace(said, reworded)}, SUITE)


@pytest.mark.parametrize("checks", [
    {},
    {"behavioral/a/check_a.py": CHECK.replace("get_credentials_for_identity", "get_id")},
    {"behavioral/a/check_a.py": CHECK.replace('"IdentitySession"', '"Other"')},
])
def test_a_session_name_no_check_of_the_operation_measures_as_an_example_gives_it_is_refused(checks):
    with pytest.raises(ValueError, match="compare a session with 0 names"):
        f.build(PAGES, ("0" * 40, checks))


def test_stale_reads_the_fields_and_not_the_date_or_the_commit():
    built = f.build(PAGES, SUITE)
    vendored = json.loads(json.dumps({**built, "_source": {**built["_source"], "retrieved": "2000-01-01"}}))

    assert not f.stale(vendored, PAGES, ("1" * 40, SUITE[1]))
    assert f.stale({**vendored, "identitySession": {}}, PAGES, SUITE)


def test_the_vendored_file_is_what_its_fetcher_writes():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))

    assert vendored["_source"]["fetcher"] == "tools/aws/fetch_cognito_guide.py"
    assert vendored["identitySession"]["sessionName"] == {"member": "RoleSessionName",
                                                          "value": "CognitoIdentityCredentials"}
    assert vendored["guestSessionPolicy"]["managedPolicy"] == "AmazonCognitoUnAuthedIdentitiesSessionPolicy"
