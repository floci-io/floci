#!/usr/bin/env python3
"""Tests for fetch_ses_deed_permissions.py, on a page in the Amazon SES developer guide's markup."""
from __future__ import annotations

import pytest

import fetch_ses_deed_permissions as f

COMMAND = ('<p>To create a replica identity based on a parent identity configured with Easy DKIM,\n'
           '                you need to specify the parent\'s domain name, the region where you want to create\n'
           '                the replica identity, and the parent\'s DKIM signing region as shown in this\n'
           '                example:</p>\n\n            <pre class="programlisting"><div class="code-btn-container">'
           '<div class="btn-copy-code" title="Copy"><awsui-icon name="copy"></awsui-icon></div></div><!--DEBUG: cli '
           '(none)--><code class="nohighlight">aws sesv2 create-email-identity --email-identity <code '
           'class="replaceable">example.com</code> --region <code class="replaceable">us-west-2</code> '
           '--dkim-signing-attributes \'<span>{</span>"DomainSigningAttributesOrigin": "<code class="replaceable">'
           'AWS_SES_US_EAST_1</code>"}\'</code></pre>')
NOTE = ('<div class="awsdocs-note"><div class="awsdocs-note-title"><div class="awsdocs-block-title">Note</div></div>'
        '<div class="awsdocs-note-text"><p>The <code class="code">AWS_SES_</code> prefix indicates that DKIM was '
        'configured\n for the parent identity by using Easy DKIM, and <code class="code">US_EAST_1</code>\n is the '
        'AWS Region where it was created.</p></div></div>')
REPLACEMENTS = ('<p>Replace <code class="replaceable">example.com</code> with the parent domain\n'
                '                        identity being replicated.</p>',
                '<p>Replace <code class="replaceable">us-west-2</code> with the region where the\n'
                '                        replica domain identity will be created.</p>',
                '<p>Replace <code class="replaceable">AWS_SES_US_EAST_1</code> with the parent\'s\n'
                '                        DKIM signing region that represents its Easy DKIM signing configuration '
                'that\n                        will be replicated to the replica identity.</p>' + NOTE)
NEEDS = ('<p>Standard permissions for creating email identities in the replica\n                        region.</p>',
         '<p>Permission to replicate the DKIM signing key from the parent\n                        region.</p>')
POLICY_JSON = ('<span>{</span>\n  "Version":"2012-10-17",\n  "Statement": [\n    <span>{</span>\n      "Effect": "Allow",'
               '\n      "Action": "ses:ReplicateEmailIdentityDKIMSigningKey",\n      "Resource": '
               '"arn:aws:ses:us-east-1:123456789124:identity/example.com",\n      "Condition": <span>{</span>\n'
               '        "ForAllValues:StringEquals": <span>{</span>\n           "ses:ReplicaRegion": ["us-east-1"]\n'
               '        }\n      }\n    }\n  ]\n}')


def ordered(*items: str) -> str:
    return ('\n            <div class="orderedlist">\n            <ol>'
            + "".join(f"<li>\n                    {item}\n                </li>" for item in items) + "</ol></div>")


def preceding(*items: str) -> str:
    return "<p>In the preceding example:</p>" + ordered(*(items or REPLACEMENTS))


def needs(*items: str) -> str:
    return "<p>To use DEED, you need:</p>" + ordered(*(items or NEEDS))


def policy(document: str = POLICY_JSON) -> str:
    return ('<p>The following policy allows DKIM signing key replication from a parent\n                    identity '
            'to specified replica regions:</p>\n<awsdocs-tabs><dl style="display: none"><dt>JSON</dt><dd tab-id="json">'
            '<pre class="programlisting" data-example-id="1"><div class="code-btn-container"><div '
            'class="btn-copy-code" title="Copy"><awsui-icon name="copy"></awsui-icon></div></div><!--DEBUG: cli '
            '(json)--><code class="json "><code class="userinput">' + document + '</code>\n</code></pre></dd></dl>'
            '</awsdocs-tabs>')


def page(*parts: str) -> str:
    return ('<html><body><nav>Amazon SES</nav><div id="main-col-body">' + "".join(parts)
            + '</div><div id="js_error_message"></div></body></html>')


def served(*parts: str):
    return {f.PAGE: page(*(parts or (COMMAND, preceding(), needs(), policy())))}.__getitem__


def test_the_command_its_values_the_requirements_and_the_policy_are_copied_with_what_they_name():
    built = f.build(served())
    assert built["_source"]["page"] == f.PAGE
    assert built["command"] == {
        "sentence": "To create a replica identity based on a parent identity configured with Easy DKIM, you need to "
                    "specify the parent's domain name, the region where you want to create the replica identity, and "
                    "the parent's DKIM signing region as shown in this example:",
        "command": "aws sesv2 create-email-identity --email-identity example.com --region us-west-2 "
                   "--dkim-signing-attributes '{\"DomainSigningAttributesOrigin\": \"AWS_SES_US_EAST_1\"}'",
        "client": "sesv2", "operation": "create-email-identity", "options": {
            "--email-identity": "example.com", "--region": "us-west-2",
            "--dkim-signing-attributes": {"DomainSigningAttributesOrigin": "AWS_SES_US_EAST_1"}}}
    assert [(each["value"], each["role"], each["option"], each.get("field")) for each in built["replacements"]] == [
        ("example.com", "parentIdentity", "--email-identity", None),
        ("us-west-2", "replicaRegion", "--region", None),
        ("AWS_SES_US_EAST_1", "parentRegion", "--dkim-signing-attributes", "DomainSigningAttributesOrigin")]
    assert built["replacements"][1]["sentence"] == \
        "Replace us-west-2 with the region where the replica domain identity will be created."
    assert built["note"] == {
        "sentence": "The AWS_SES_ prefix indicates that DKIM was configured for the parent identity by using Easy "
                    "DKIM, and US_EAST_1 is the AWS Region where it was created.",
        "prefix": "AWS_SES_", "region": "US_EAST_1"}
    assert built["requirements"] == {"sentence": "To use DEED, you need:", "items": [
        "Standard permissions for creating email identities in the replica region.",
        "Permission to replicate the DKIM signing key from the parent region."]}
    assert built["policy"]["document"]["Statement"][0] == {
        "Effect": "Allow", "Action": "ses:ReplicateEmailIdentityDKIMSigningKey",
        "Resource": "arn:aws:ses:us-east-1:123456789124:identity/example.com",
        "Condition": {"ForAllValues:StringEquals": {"ses:ReplicaRegion": ["us-east-1"]}}}


@pytest.mark.parametrize("parts, message", [
    ((COMMAND.replace("where you want to create", "where you create"), preceding(), needs(), policy()),
     "how to create a replica identity"),
    ((COMMAND.replace("aws sesv2", "sesv2"), preceding(), needs(), policy()), "not an AWS CLI call"),
    ((COMMAND, preceding(REPLACEMENTS[0], REPLACEMENTS[1].replace("will be created", "lives"), REPLACEMENTS[2]),
      needs(), policy()), "says something else of it"),
    ((COMMAND, preceding(REPLACEMENTS[0].replace("example.com</code>", "example.org</code>"), *REPLACEMENTS[1:]),
      needs(), policy()), "names no value of its command"),
    ((COMMAND, preceding(*REPLACEMENTS[:2]), needs(), policy()), "not what each of"),
    ((COMMAND, preceding(REPLACEMENTS[0], REPLACEMENTS[1], REPLACEMENTS[2].replace("prefix indicates", "prefix says")),
      needs(), policy()), "notes saying what the parent region's value is made of"),
    ((COMMAND, preceding(), needs(NEEDS[1], NEEDS[0]), policy()), "not the permission to create the identity"),
    ((COMMAND, preceding(), needs(NEEDS[0]), policy()), "not the permission to create the identity"),
    ((COMMAND, preceding(), needs(), policy(POLICY_JSON[:-1])), "not JSON"),
    ((COMMAND, preceding(), needs()), "what the example policy allows"),
])
def test_a_page_whose_wording_changed_is_refused(parts, message):
    with pytest.raises(ValueError, match=message):
        f.build(served(*parts))


def test_a_page_without_its_main_column_is_refused():
    with pytest.raises(ValueError, match="no main column"):
        f.build({f.PAGE: "<html><body>Amazon SES</body></html>"}.__getitem__)


def test_the_file_is_stale_when_the_page_says_something_else():
    vendored = f.build(served())
    assert not f.stale(vendored, served())
    assert f.stale(vendored, served(COMMAND.replace("us-west-2</code>", "eu-west-1</code>"),
                                    preceding(REPLACEMENTS[0], REPLACEMENTS[1].replace("us-west-2", "eu-west-1"),
                                              REPLACEMENTS[2]), needs(), policy()))
