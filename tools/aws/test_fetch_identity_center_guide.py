#!/usr/bin/env python3
"""Tests for fetch_identity_center_guide.py, on pages in the layout of the IAM Identity Center User Guide's, a model in
the layout of botocore's IAM model and refusals in the layout of service-linked-role-refusals.json."""

from __future__ import annotations

import json

import pytest

import fetch_identity_center_guide as f

SLR_PAGE = f.GUIDE + "using-service-linked-roles.html"
TROUBLESHOOTING = f.GUIDE + "troubleshooting.html"
IDENTITY_POLICIES = f.GUIDE + "iam-auth-access-using-id-policies.html"
RESERVED = ("The AWSSSOServiceRolePolicy service-linked role permissions policy allows IAM Identity Center to complete "
            "the following on roles on the path “/aws-reserved/sso.amazonaws.com/” and with the name prefix "
            "“AWSReservedSSO_”:")
LISTED = """<div class="itemizedlist">
    <ul class="itemizedlist"><li class="listitem"><p><code class="code">iam:AttachRolePolicy</code></p></li>
    <li class="listitem"><p><code class="code">iam:DeleteRole</code></p></li></ul></div>"""
PROTECTED = ("When reviewing IAM Roles in an account, you may notice role names beginning with ‘AWSReservedSSO_’. "
             "These are the roles which the IAM Identity Center service has created in the account. Attempting to "
             "modify these roles from within the IAM console will result in the following error:")
ERROR = ("""<pre class="programlisting"><div class="code-btn-container"><div class="btn-copy-code" title="Copy">"""
         """</div></div><!--DEBUG: cli ()--><code class="nohighlight">'Cannot perform the operation on the """
         """protected role 'AWSReservedSSO_<code class="replaceable">RoleName_Here</code>' - this role is only """
         """modifiable by AWS'</code></pre>""")
MESSAGE = "Cannot perform the operation on the protected role '{RoleName}' - this role is only modifiable by AWS"
PAGES = {
    SLR_PAGE: f"""<div id="main-col-body"><h1 id="using-service-linked-roles">Using service-linked roles</h1>
<p>{RESERVED}</p>
{LISTED}
<p>The policy allows it to complete the following on SAML providers with name prefix as “AWSSSO_”:</p>
</div>""",
    TROUBLESHOOTING: f"""<div id="main-col-body">
<h2 id="issue4">I get a ‘Cannot perform the operation on the protected role' error when modifying an IAM role</h2>
<p>{PROTECTED}</p>
{ERROR}
<p>These roles can only be modified from the IAM Identity Center Administrator console.</p>
</div>""",
    IDENTITY_POLICIES: """<div id="main-col-body"><h2 id="policy-example">Example</h2>
<p>Allow <code class="code">sso:ListInstances</code> and <code class="code">sso:ListInstances</code>, then
<code class="code">iam:GetRole</code> where <code class="code">aws:RequestedRegion</code> is one.</p>
<p>Replace <code class="code">service:ActionOne</code> with an action.</p><p>No action here.</p>
<p>Sessions may call <code class="code">sso:ImportDocument</code>.</p></div>""",
}
TOC = json.dumps({"contents": [{"href": url[len(f.GUIDE):]} for url in PAGES]})
IAM_REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/iam/iam.json"
SSO_REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/sso/sso.json"
REFERENCE = {
    f.REFERENCE_INDEX: json.dumps([{"service": "iam", "url": IAM_REFERENCE}, {"service": "sso", "url": SSO_REFERENCE},
                                   {"service": "s3", "url": IAM_REFERENCE.replace("iam", "s3")}]),
    IAM_REFERENCE: json.dumps({"Name": "iam", "Actions": [{"Name": name} for name in (
        "AttachRolePolicy", "DeleteRole", "GetRole")]}),
    SSO_REFERENCE: json.dumps({"Name": "sso", "Actions": [{"Name": "ListInstances"}]}),
}
# AWS managed policies' documents: one granting an action the Service Reference does not list.
MANAGED = {"AllowList": {"Statement": [{"Effect": "Deny", "NotAction": ["sso:ImportDocument", "iam:List*"],
                                        "Resource": "*"}]},
           "Single": {"Statement": {"Effect": "Allow", "Action": "iam:GetRole", "Resource": "*"}}}


def model() -> dict:
    """botocore's IAM model as far as the refusal reads it: each operation's input and errors, and the errors."""
    def operation(member: str, *errors: str) -> dict:
        return {"input": {"shape": member + "Request"}, "errors": [{"shape": error} for error in errors]}
    return {
        "operations": {
            "AttachRolePolicy": operation("Role", "NoSuchEntityException", "UnmodifiableEntityException"),
            "DeleteRole": operation("Role", "UnmodifiableEntityException"),
            "DeleteUser": operation("User", "UnmodifiableEntityException"),
            "GetRole": operation("Role", "NoSuchEntityException"),
            "TagRole": operation("Role", "NoSuchEntityException"),
        },
        "shapes": {
            "RoleRequest": {"type": "structure", "members": {"RoleName": {"shape": "roleName"}}},
            "UserRequest": {"type": "structure", "members": {"UserName": {"shape": "userName"}}},
            "NoSuchEntityException": {"type": "structure", "error": {"code": "NoSuchEntity", "httpStatusCode": 404},
                                      "exception": True},
            "UnmodifiableEntityException": {"type": "structure",
                                            "error": {"code": "UnmodifiableEntity", "httpStatusCode": 400},
                                            "exception": True},
        },
    }


SUITE = {"refusals": [{"operation": "DeleteRole", "code": "UnmodifiableEntity", "status": 400, "message": MESSAGE}]}


def fetch(pages: dict[str, str]):
    served = {f.TOC: TOC, **REFERENCE, **pages}
    return lambda url: served[url]


def build(pages: dict[str, str] = PAGES, suite: dict = SUITE) -> dict:
    return f.build(fetch(pages), model(), "botocore (test)", suite, MANAGED)


def test_the_roles_identity_center_makes_come_with_the_actions_its_role_is_allowed_on_them():
    assert build()["reservedRoles"] == [{
        "page": SLR_PAGE, "text": RESERVED, "path": "/aws-reserved/sso.amazonaws.com/", "namePrefix": "AWSReservedSSO_",
        "actions": ["iam:AttachRolePolicy", "iam:DeleteRole"]}]


def test_the_error_names_its_role_by_the_member_and_takes_its_code_status_and_operations_from_the_suite_and_model():
    assert build()["protectedRoles"] == [{
        "page": TROUBLESHOOTING, "section": "issue4", "text": PROTECTED, "namePrefix": "AWSReservedSSO_",
        "message": MESSAGE, "roleMember": "RoleName", "code": "UnmodifiableEntity", "status": 400,
        "operations": ["AttachRolePolicy", "DeleteRole"]}]


def test_every_paragraph_naming_an_action_is_copied_with_its_section_each_action_once():
    statements = build()["statements"]
    assert [statement["actions"] for statement in statements] == [
        ["iam:AttachRolePolicy"], ["iam:DeleteRole"], ["sso:ListInstances", "iam:GetRole"], ["sso:ImportDocument"]]
    assert statements[-2]["page"] == IDENTITY_POLICIES
    assert statements[-2]["section"] == "policy-example"


def test_an_error_the_suite_records_under_no_code_is_refused():
    with pytest.raises(ValueError, match="under 0 codes and members"):
        build(suite={"refusals": []})


def test_the_operations_are_those_taking_the_member_the_suite_writes_the_role_as():
    renamed = {"refusals": [{**SUITE["refusals"][0], "message": MESSAGE.replace("RoleName", "Name")}]}
    with pytest.raises(ValueError, match="answers UnmodifiableEntity on a Name"):
        build(suite=renamed)


def test_an_error_the_suite_records_under_two_codes_is_refused():
    twice = {"refusals": [*SUITE["refusals"], {**SUITE["refusals"][0], "code": "AccessDenied"}]}
    with pytest.raises(ValueError, match="under 2 codes and members"):
        build(suite=twice)


def test_an_error_naming_no_role_of_the_prefix_is_refused():
    renamed = {**PAGES, TROUBLESHOOTING: PAGES[TROUBLESHOOTING].replace("'AWSReservedSSO_<code", "'Other_<code")}
    with pytest.raises(ValueError, match="does not name one role of the prefix AWSReservedSSO_"):
        build(renamed)


def test_an_error_not_wrapped_in_quotes_is_refused():
    bare = {**PAGES, TROUBLESHOOTING: PAGES[TROUBLESHOOTING].replace(">'Cannot", ">Cannot")}
    with pytest.raises(ValueError, match="is not wrapped in quotes"):
        build(bare)


def test_a_guide_giving_no_reserved_path_is_refused():
    reworded = {**PAGES, SLR_PAGE: PAGES[SLR_PAGE].replace("on roles on the path", "on roles under")}
    with pytest.raises(ValueError, match="gives the path and name prefix"):
        build(reworded)


def test_a_reserved_path_with_no_action_listed_after_it_is_refused():
    unlisted = {**PAGES, SLR_PAGE: PAGES[SLR_PAGE].replace(LISTED, "")}
    with pytest.raises(ValueError, match="lists no action in code after"):
        build(unlisted)


def test_a_guide_giving_no_protected_role_error_is_refused():
    reworded = {**PAGES, TROUBLESHOOTING: PAGES[TROUBLESHOOTING].replace("will result in", "gives")}
    with pytest.raises(ValueError, match="gives the error a change to a role"):
        build(reworded)


def test_an_error_of_a_prefix_no_reserved_path_has_is_refused():
    other = {**PAGES, SLR_PAGE: PAGES[SLR_PAGE].replace("“AWSReservedSSO_”", "“AWSOther_”")}
    with pytest.raises(ValueError, match="which no path the guide gives"):
        build(other)


def test_a_guide_naming_no_action_is_refused():
    with pytest.raises(ValueError, match="names an action in code"):
        f.guide_statements({SLR_PAGE: "<p>No action.</p>"}, set())


def test_a_condition_key_or_placeholder_written_as_an_action_is_no_action():
    texts = [statement["text"] for statement in build()["statements"]]
    assert not [said for said in texts if "service:ActionOne" in said]
    assert build()["statements"][-2]["actions"] == ["sso:ListInstances", "iam:GetRole"]


def test_an_action_an_aws_managed_policy_names_by_itself_is_one():
    assert f.policy_actions(MANAGED) == {"sso:importdocument", "iam:getrole"}


def test_a_reserved_path_listing_what_the_reference_lists_as_no_action_is_refused():
    other = {**PAGES, SLR_PAGE: PAGES[SLR_PAGE].replace("iam:DeleteRole", "iam:DeleteRoles")}
    with pytest.raises(ValueError, match="lists as no action"):
        build(other)


def test_fetch_all_reads_the_table_of_contents_and_every_page_it_lists():
    assert set(f.fetch_all(fetch(PAGES))) == {f.TOC, *PAGES, f.REFERENCE_INDEX, IAM_REFERENCE, SSO_REFERENCE}
