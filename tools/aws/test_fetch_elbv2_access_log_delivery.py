#!/usr/bin/env python3
"""Tests for fetch_elbv2_access_log_delivery.py, on a page in the Application Load Balancers guide's markup."""
from __future__ import annotations

import pytest

import fetch_elbv2_access_log_delivery as f

POLICY = ('<p>This policy grants permissions to the log delivery service.</p><pre class="programlisting">'
          '<code class="json">{\n  "Version":"2012-10-17",\n  "Statement": [\n    {\n      "Effect": "Allow",\n'
          '      "Principal": {\n        "Service": "logdelivery.elasticloadbalancing.amazonaws.com"\n      },\n'
          '      "Action": "s3:PutObject",\n      "Resource": "arn:aws:s3:::amzn-s3-demo-bucket/prefix/AWSLogs/'
          '123456789012/*"\n    }\n  ]\n}</code></pre>')
FRAGMENT = ('<p>Use aws:SourceArn to ensure that only load balancers from the specified Region and account can use your '
            'bucket.</p><pre class="programlisting"><code>"Condition": { "ArnLike": { "aws:SourceArn": "x" } }</code>'
            '</pre>')
DENY = ('<p>For example, if you used the aws:PrincipalServiceNamesList condition, add it as follows:</p><pre><code>'
        '{"Effect": "Deny", "Principal": "*"}</code></pre>')
LEGACY = ('<p>Previously, for Regions available before August 2022, we required a policy. For reference, here are the IDs '
          'of the Elastic Load Balancing accounts to specify in Principal in the legacy policy. Note that Regions that '
          'are not in this list do not support the legacy policy.</p><div class="itemizedlist"><ul class="itemizedlist">'
          '<li class="listitem">\n<p>US East (N. Virginia) – 127311923021</p>\n</li><li class="listitem">\n'
          '<p>South America (S&atilde;o Paulo) – 507241528517</p>\n</li></ul></div>')
OUTPOSTS = ('<p>The following policy grants permissions to the specified log delivery service. Use this policy for load '
            'balancers in Outposts Zones.</p><pre><code>{"Effect": "Allow", "Principal": {"Service": '
            '"logdelivery.elb.amazonaws.com"}, "Action": "s3:PutObject"}</code></pre>')


def page(*parts: str) -> str:
    return f'<div id="main-col-body">{"".join(parts)}</div><div class="prev-next"></div>'


def build(*parts: str) -> dict:
    return f.build({f.PAGE: page(*parts)}.__getitem__)


def test_each_statement_allowing_a_service_principal_is_kept_with_the_sentence_before_its_policy():
    assert build(POLICY, FRAGMENT, DENY, LEGACY, OUTPOSTS)["policies"] == [
        {"sentence": "This policy grants permissions to the log delivery service.",
         "service": "logdelivery.elasticloadbalancing.amazonaws.com", "action": "s3:PutObject"},
        {"sentence": "The following policy grants permissions to the specified log delivery service. Use this policy "
                     "for load balancers in Outposts Zones.",
         "service": "logdelivery.elb.amazonaws.com", "action": "s3:PutObject"}]


def test_the_legacy_policys_accounts_are_kept_by_the_region_name_the_guide_gives():
    assert build(POLICY, LEGACY)["legacyAccounts"] == {
        "sentence": "here are the IDs of the Elastic Load Balancing accounts to specify in Principal in the legacy "
                    "policy.",
        "accounts": [{"region": "US East (N. Virginia)", "account": "127311923021"},
                     {"region": "South America (São Paulo)", "account": "507241528517"}]}


def test_a_page_giving_no_policy_no_legacy_list_or_an_item_in_another_form_is_refused():
    with pytest.raises(ValueError, match="gives no policy allowing a service principal"):
        build(FRAGMENT, LEGACY)
    with pytest.raises(ValueError, match="opens the legacy policy's accounts 0 times"):
        build(POLICY)
    with pytest.raises(ValueError, match="in a form not read"):
        build(POLICY, LEGACY.replace("US East (N. Virginia) – 127311923021", "US East (N. Virginia): 127311923021"))


def test_the_file_is_stale_when_the_page_says_something_else():
    vendored = build(POLICY, LEGACY)
    assert not f.stale(vendored, page(POLICY, LEGACY))
    assert f.stale(vendored, page(POLICY, LEGACY.replace("127311923021", "127311923022")))


def test_the_vendored_file_names_its_fetcher():
    assert build(POLICY, LEGACY)["_source"]["fetcher"] == "tools/aws/fetch_elbv2_access_log_delivery.py"
