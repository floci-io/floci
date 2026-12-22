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


def build(page: str = PAGE) -> dict:
    return f.build({f.PAGE: page}.__getitem__)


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
    assert not f.stale(vendored, {f.PAGE: PAGE})
    assert f.stale(vendored, {f.PAGE: PAGE.replace("explicit deny in a service control policy",
                                                   "explicit deny in an organization policy")})
