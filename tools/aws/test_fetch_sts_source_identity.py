#!/usr/bin/env python3
"""Tests for fetch_sts_source_identity.py, on a page in the IAM user guide's markup."""
from __future__ import annotations

import pytest

import fetch_sts_source_identity as f

PERMISSIONS = ("<h2>Permissions required to set source identity</h2><ul><li><p>To specify a source identity, "
               "principals (IAM users and roles) must have permissions to <code>sts:SetSourceIdentity</code>. As the "
               "administrator, you can configure this.</p></li><li><p>When you assume a role with another role, called "
               "<a>role chaining</a>, permissions for <code>sts:SetSourceIdentity</code> are required in both the "
               "permissions policy of the principal who is assuming the role and in the role trust policy of the "
               "target role. Otherwise, the assume role operation will fail.</p></li></ul>")
THINGS = ("<h2>Things to know about source identity</h2><p>The value that is set persists when a role is used to "
          "assume another role through the AWS CLI or AWS API, known as <a>role chaining</a>. The value that is set "
          "cannot be changed during the role session.</p><p>When an identity sets a source identity, the "
          "<code>sts:SourceIdentity</code> key is present in the request. For subsequent actions taken during the "
          "role session, the <code>aws:SourceIdentity</code> key is present in the request.</p>")
ASSUME_ROLE = ("<h2>Using source identity with AssumeRole</h2><p>To pass source identity while assuming a role, use "
               "the <code>-–source-identity</code> AWS CLI option or the <code>SourceIdentity</code> AWS API "
               "parameter.</p>")
SAML = "<h2>Using source identity with AssumeRoleWithSAML</h2><p>Set a SAML attribute.</p>"
CHAINED = ("<h2>Control access using source identity information</h2><p>Therefore, both the "
           "<code>aws:SourceIdentity</code> and <code>sts:SourceIdentity</code> keys are present in the request "
           "context.</p>")


def page(*parts: str) -> str:
    sections = parts or (THINGS, PERMISSIONS, ASSUME_ROLE, SAML, CHAINED)
    return f'<div id="main-col-body"><h1>Monitor</h1>{"".join(sections)}</div><div class="prev-next"></div>'


def test_each_operation_naming_its_parameter_is_read_with_the_key_it_carries():
    built = f.build(lambda url: page())
    # A section naming no API parameter, as the SAML one, is not read here.
    assert built["keys"] == [{"operation": "AssumeRole", "member": "SourceIdentity", "key": "sts:SourceIdentity",
                              "row": "To pass source identity while assuming a role, use the -–source-identity AWS "
                                     "CLI option or the SourceIdentity AWS API parameter."}]
    assert built["permission"]["action"] == "sts:SetSourceIdentity"
    assert built["permission"]["chaining"].startswith("When you assume a role with another role, called role chaining")
    assert built["sessionKey"]["key"] == "aws:SourceIdentity"
    assert built["persists"].endswith("The value that is set cannot be changed during the role session.")


def test_a_page_whose_layout_or_wording_changed_is_refused():
    with pytest.raises(ValueError, match="names no API parameter"):
        f.build(lambda url: page(THINGS, PERMISSIONS, SAML, CHAINED))
    with pytest.raises(ValueError, match="which action specifying a source identity needs"):
        f.build(lambda url: page(THINGS, ASSUME_ROLE, CHAINED))
    with pytest.raises(ValueError, match="names sts:SetSourceIdentity for setting"):
        f.build(lambda url: page(THINGS, PERMISSIONS.replace("permissions for <code>sts:SetSourceIdentity",
                                                             "permissions for <code>sts:SetOther"),
                                 ASSUME_ROLE, CHAINED))
    with pytest.raises(ValueError, match="other keys for a chained request"):
        f.build(lambda url: page(THINGS, PERMISSIONS, ASSUME_ROLE,
                                 CHAINED.replace("<code>aws:SourceIdentity", "<code>aws:Other")))


def test_the_file_is_stale_when_the_page_says_something_else():
    vendored = f.build(lambda url: page())
    assert not f.stale(vendored, page())
    assert f.stale(vendored, page(THINGS, PERMISSIONS, ASSUME_ROLE.replace("<code>SourceIdentity", "<code>Identity"),
                                  CHAINED))
