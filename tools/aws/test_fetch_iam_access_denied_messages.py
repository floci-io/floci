#!/usr/bin/env python3
"""Tests for fetch_iam_access_denied_messages.py."""
from __future__ import annotations

import pytest

import fetch_iam_access_denied_messages as f


def example(policy_type: str, denial: str, title: str, *lines: str, suffix: str = "") -> str:
    """An example heading and its message as the troubleshooting page lays one out."""
    message = "\n".join(lines)
    return (f'<h3 id="access-denied-{policy_type}-examples-{denial}{suffix}">{title}</h3>'
            '<div class="orderedlist"><ol><li><p>Check for a statement.</p></li></ol></div>'
            '<pre class="programlisting"><div class="code-btn-container"></div><code class="json ">'
            f"{message}</code></pre>")


PAGE = ("<html><body><h2>Access denied error message examples</h2>"
        + example("scp", "explicit", "Access denied due to a service control policy &ndash; explicit denial",
                  "User: arn:aws:iam::777788889999:user/MaryMajor is not authorized to perform: "
                  "codecommit:ListRepositories",
                  "with an explicit deny in a service control policy: arn:aws:organizations::777788889999:policy/"
                  "o-exampleorgid/service_control_policy/p-examplepolicyid123")
        + example("vpc-endpoint", "implicit", "Access denied due to a VPC endpoint policy &ndash; implicit denial",
                  "User: arn:aws:iam::123456789012:user/MaryMajor is not authorized to perform: "
                  "codecommit:ListRepositories",
                  "because no VPC endpoint policy allows the codecommit:ListRepositories action", suffix=".title")
        + example("vpc-endpoint", "explicit", "Access denied due to a VPC endpoint policy &ndash; explicit denial",
                  "User: arn:aws:iam::123456789012:user/John is not authorized to perform: codedeploy:ListDeployments",
                  "on resource: arn:aws:codedeploy:us-east-1:123456789012:deploymentgroup:*",
                  "with an explicit deny in a VPC endpoint policy", suffix=".title")
        + example("role-trust-policy", "explicit", "Access denied due to role trust policies &ndash; explicit denial",
                  "User: arn:aws:iam::777788889999:user/MaryMajor is not authorized to perform: sts:AssumeRole",
                  "with an explicit deny in the role trust policy")
        + "<h2>Troubleshoot access denied errors</h2></body></html>")




def bpa_example(setting: str, *lines: str) -> str:
    """A Block Public Access setting's list item and its example message as the S3 page lays one out."""
    message = "\n".join(lines)
    return (f'<li class="listitem"><p><code class="code">{setting}</code> \u2013 This setting applies to requests.</p>'
            '<ul class="itemizedlist"><li class="listitem"><p>Calls fail.</p></li></ul>'
            '<pre class="programlisting"><div class="code-btn-container"></div><code class="nohighlight">'
            f"{message}</code></pre></li>")


S3_PAGE = ('<html><body><h3 id="access-denied-bpa-examples">Access denied due to Block Public Access settings</h3>'
           '<div class="itemizedlist"><ul class="itemizedlist">'
           + bpa_example("BlockPublicAcls", "An error occurred (AccessDenied) when calling the CopyObject operation: ",
                         "User: arn:aws:sts::<code class=\"replaceable\">123456789012</code>:user/MaryMajor is not "
                         "authorized to ",
                         'perform: s3:CopyObject on resource: "arn:aws:s3:::amzn-s3-demo-bucket1/object-name" ',
                         "because public ACLs are prevented by the BlockPublicAcls setting in S3 Block Public Access.")
           + bpa_example("IgnorePublicAcls", "User: arn:aws:iam::123456789012:user/MaryMajor is not authorized to "
                         "perform: ", "s3:GetObject because no resource-based policy allows the s3:GetObject action")
           + bpa_example("RestrictPublicBuckets", "User: arn:aws:iam::123456789012:user/MaryMajor is not authorized to "
                         "perform: ", 's3:GetObject on resource: "arn:aws:s3:::amzn-s3-demo-bucket1/object-name" with ',
                         "an explicit deny in a resource-based policy")
           + '</ul></div><h2 id="access-denied-requester-pays">Requester Pays</h2>'
             "<pre>User: arn:aws:iam::1:user/x is not authorized to perform: s3:GetObject because of a payer</pre>"
             "</body></html>")


def build(page: str = PAGE, s3_page: str = S3_PAGE) -> dict:
    return f.build({f.PAGE: page, f.S3_PAGE: s3_page}.__getitem__)


def test_each_example_is_copied_with_the_policy_type_its_message_names_and_the_reason_it_gives():
    types = build()["policyTypes"]
    assert list(types) == ["role-trust-policy", "scp", "vpc-endpoint"]
    assert types["vpc-endpoint"]["name"] == "VPC endpoint policy"
    assert types["vpc-endpoint"]["noAllow"] == {
        "message": "because no VPC endpoint policy allows the codecommit:ListRepositories action",
        "reason": "because no VPC endpoint policy allows the {action} action",
        "heading": "Access denied due to a VPC endpoint policy \u2013 implicit denial"}
    assert types["vpc-endpoint"]["explicitDeny"]["reason"] == "with an explicit deny in a VPC endpoint policy"
    assert types["vpc-endpoint"]["explicitDeny"]["namesPolicyArn"] is False
    assert types["scp"]["explicitDeny"]["reason"] == "with an explicit deny in a service control policy"
    assert types["scp"]["explicitDeny"]["namesPolicyArn"] is True
    assert types["role-trust-policy"]["explicitDeny"]["reason"] == "with an explicit deny in the role trust policy"
    assert "noAllow" not in types["scp"]


def test_each_block_public_access_example_gives_its_setting_its_message_and_its_reason():
    settings = build()["blockPublicAccess"]
    assert list(settings) == ["BlockPublicAcls", "IgnorePublicAcls", "RestrictPublicBuckets"]
    assert settings["BlockPublicAcls"] == {
        "message": "User: arn:aws:sts::123456789012:user/MaryMajor is not authorized to perform: s3:CopyObject on "
                   'resource: "arn:aws:s3:::amzn-s3-demo-bucket1/object-name" because public ACLs are prevented by '
                   "the BlockPublicAcls setting in S3 Block Public Access.",
        "reason": "because public ACLs are prevented by the BlockPublicAcls setting in S3 Block Public Access.",
        "operation": "CopyObject", "action": "s3:CopyObject"}
    assert "operation" not in settings["IgnorePublicAcls"] and "action" not in settings["IgnorePublicAcls"]
    assert settings["IgnorePublicAcls"]["reason"] == "because no resource-based policy allows the {action} action"
    assert (settings["IgnorePublicAcls"]["policyType"], settings["IgnorePublicAcls"]["denial"]) == (
        "resource-based policy", "noAllow")
    assert settings["RestrictPublicBuckets"]["reason"] == "with an explicit deny in a resource-based policy"
    assert settings["RestrictPublicBuckets"]["denial"] == "explicitDeny"


@pytest.mark.parametrize("s3_page, message", [
    ("<html><body><p>No section.</p></body></html>", "no 'access-denied-bpa-examples' section"),
    (S3_PAGE.replace("perform: s3:CopyObject on", "perform s3:CopyObject on"), "example of BlockPublicAcls says"),
    (S3_PAGE.replace("IgnorePublicAcls", "BlockPublicAcls"), "two example messages of BlockPublicAcls"),
    (S3_PAGE.replace('<code class="code">BlockPublicAcls</code> \u2013', "<code>BlockPublicAcls</code>:"),
     "under no Block Public Access setting"),
    (S3_PAGE.replace("<pre", "<div").replace("</pre>", "</div>"), "gives no example message of a Block"),
])
def test_a_changed_s3_page_is_refused(s3_page, message):
    with pytest.raises(ValueError, match=message):
        build(s3_page=s3_page)


@pytest.mark.parametrize("page, message", [
    ("<html><body><p>No examples.</p></body></html>", "gives no access denied example"),
    (PAGE.replace("because no VPC endpoint policy allows", "since no VPC endpoint policy allows"),
     "implicit denial example of vpc-endpoint"),
    (PAGE.replace("with an explicit deny in the role", "explicitly denied by the role"),
     "explicit denial example of role-trust-policy"),
    (PAGE.replace("explicit deny in a VPC endpoint policy", "explicit deny in a VPC endpoint document"),
     "name it"),
    (PAGE.replace('<pre class="programlisting">', "<div>", 1).replace("</pre>", "</div>", 1),
     "gives no example message"),
])
def test_a_changed_page_is_refused(page, message):
    with pytest.raises(ValueError, match=message):
        build(page)


def test_verify_finds_a_page_that_changed_but_not_a_new_date():
    vendored = build()
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, {f.PAGE: PAGE, f.S3_PAGE: S3_PAGE})
    assert f.stale(vendored, {f.PAGE: PAGE.replace("explicit deny in a service control policy",
                                                   "explicit deny in an organization policy"), f.S3_PAGE: S3_PAGE})
    assert f.stale(vendored, {f.PAGE: PAGE, f.S3_PAGE: S3_PAGE.replace("prevented by", "blocked by")})
