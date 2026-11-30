#!/usr/bin/env python3
"""Tests for fetch_sts_session_tags.py, on a page in the IAM user guide's markup."""
from __future__ import annotations

import pytest

import fetch_sts_session_tags as f

THINGS = ("<h2>Things to know about session tags</h2><p>When using session tags, trust policies for all roles connected "
          "to the identity provider (IdP) passing tags must have the <code>sts:TagSession</code> permission.</p><p>When "
          "you use the session credentials to make a subsequent request, the request context includes the "
          "<code>aws:PrincipalTag</code> context key.</p>")
PERMISSIONS = ("<h2>Permissions required to add session tags</h2><ul><li><p><code>aws:RequestTag</code> – Compares the "
               "tag key-value pair passed in the request with the tag pair you specified in the policy.</p></li></ul>")
SAML = ('<h2>Passing session tags using AssumeRoleWithSAML</h2><p>To pass SAML attributes as session tags, include the '
        '<code class="code">Attribute</code> element with\n the <code class="code">Name</code> attribute set to\n '
        '<code class="code">https://aws.amazon.com/SAML/Attributes/PrincipalTag:<code class="replaceable"><span>{</span>'
        'TagKey}</code></code>.\n Use the AttributeValue element.</p>')
WEB_IDENTITY = ('<h2>Passing session tags using AssumeRoleWithWebIdentity</h2><p>The nested claim format uses a structure '
                'within the\n <code class="code">https://aws.amazon.com/tags</code> namespace in the JWT. In this '
                'format:</p>')
ASSUME_ROLE = "<h2>Passing session tags using AssumeRole</h2><p>Use the Tags parameter.</p>"


def page(*parts: str) -> str:
    sections = parts or (THINGS, PERMISSIONS, ASSUME_ROLE, SAML, WEB_IDENTITY)
    return f'<div id="main-col-body"><h1>Session tags</h1>{"".join(sections)}</div><div class="prev-next"></div>'


def test_each_federated_operation_is_read_with_the_attribute_or_claim_carrying_its_tags():
    built = f.build(lambda url: page())
    federated = {entry["operation"]: entry for entry in built["federated"]}
    # A section naming neither, as AssumeRole's, is not read here.
    assert set(federated) == {"AssumeRoleWithSAML", "AssumeRoleWithWebIdentity"}
    assert federated["AssumeRoleWithSAML"]["attribute"] == "https://aws.amazon.com/SAML/Attributes/PrincipalTag:{TagKey}"
    assert federated["AssumeRoleWithWebIdentity"]["claim"] == "https://aws.amazon.com/tags"
    assert built["permission"]["action"] == "sts:TagSession"
    assert built["requestKey"]["key"] == "aws:RequestTag"
    assert built["sessionKey"]["key"] == "aws:PrincipalTag"


def test_a_page_whose_layout_or_wording_changed_is_refused():
    with pytest.raises(ValueError, match="names no attribute or claim"):
        f.build(lambda url: page(THINGS, PERMISSIONS, ASSUME_ROLE))
    with pytest.raises(ValueError, match="which action a role an identity provider passes tags to needs"):
        f.build(lambda url: page(PERMISSIONS, SAML, THINGS.replace("must have the", "should have the")))
    with pytest.raises(ValueError, match="which key the tags a request passes are present as"):
        f.build(lambda url: page(THINGS, SAML))


def test_the_file_is_stale_when_the_page_says_something_else():
    vendored = f.build(lambda url: page())
    assert not f.stale(vendored, page())
    assert f.stale(vendored, page(THINGS, PERMISSIONS, SAML.replace("PrincipalTag:", "SessionTag:"), WEB_IDENTITY))
