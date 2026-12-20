#!/usr/bin/env python3
"""Tests for fetch_bedrock_agentcore_roles.py, on pages in the AgentCore Control API reference's and the IAM user
guide's markup and on the capacity provider sample's Markdown."""
from __future__ import annotations

import pytest

import fetch_bedrock_agentcore_roles as f

API = f.API_REFERENCE


def entry(type_name: str, member: str, description: str) -> str:
    return (f'<dl><dt id="bedrockagentcorecontrol-Type-{type_name}-{member}"><b><code class="code">{member}</code>'
            f'</b></dt><dd><p>{description}</p><p>Type: String</p></dd></dl>')


OPERATOR = ("The Amazon Resource Name (ARN) of the IAM role that AgentCore assumes to manage the capacity provider, "
            "including launching, tagging, and terminating instances and their network interfaces.")
PROFILE = ("The Amazon Resource Name (ARN) of the IAM instance profile to associate with launched instances. If "
           "provided, this overrides the default instance profile.")
TABLE = ("| | Execution role | Operator role |\n|---|---|---|\n"
         "| Passed to | `create_agent_runtime(roleArn=…)` | `create_capacity_provider(permissionsConfiguration=…)` |\n"
         "| Who runs as it | your agent's code | the AgentCore service, on your behalf |\n")
TRUST = ('Both must trust `bedrock-agentcore.amazonaws.com`. Get that wrong and the API rejects the role.\n\n'
         '```python\n{"Effect": "Allow",\n "Principal": {"Service": "bedrock-agentcore.amazonaws.com"},\n'
         ' "Action": "sts:AssumeRole"}\n```\n')


def sample(table: str = TABLE, trust: str = TRUST) -> str:
    return (f"# Sample\n\n## Step by step\n\nText.\n\n## The two roles\n\nThe CapacityProvider path uses **two** "
            f"roles.\n\n{table}\n{trust}\n### The operator role defaults to your own\n\nMore.\n\n## Cost warning\n")


EC2_PAGE = ('<html><head><title>Use an IAM role to grant permissions to applications running on Amazon EC2 instances'
            '</title></head><body><div id="main-col-body"><p>The abcd role must trust the Amazon EC2 service.</p>'
            '<pre class="programlisting"><code>{ "Version":"2012-10-17", "Statement": [ { "Sid": "abcdTrustPolicy", '
            '"Effect": "Allow", "Action": "sts:AssumeRole", "Principal": {"Service": "ec2.amazonaws.com"} } ] }'
            '</code></pre><pre class="programlisting"><code>{ "Version":"2012-10-17", "Statement": [ { "Effect": '
            '"Allow", "Action": "sts:AssumeRole", "Principal": {"AWS": "arn:aws:iam::111111111111:root"} } ] }'
            '</code></pre></div></body></html>')

PAGES = {
    API + "API_PermissionsConfiguration.html": entry("PermissionsConfiguration", "capacityProviderOperatorRoleArn",
                                                     OPERATOR),
    API + "API_LaunchParameters.html": entry("LaunchParameters", "instanceProfileArn", PROFILE),
    f.SAMPLE: sample(),
    f.EC2_ROLES: EC2_PAGE,
}


def test_each_member_is_read_with_the_principal_its_role_trusts():
    built = f.build(lambda url: PAGES[url])
    by_member = {m["member"]: m for m in built["members"]}
    operator = by_member["capacityProviderOperatorRoleArn"]
    assert operator["trustedBy"] == ["bedrock-agentcore.amazonaws.com"]
    assert operator["passedIn"] == "`create_capacity_provider(permissionsConfiguration=…)`"
    assert operator["roleText"] == "Both must trust `bedrock-agentcore.amazonaws.com`."
    assert operator["description"] == OPERATOR
    assert "instanceProfile" not in operator
    # An instance profile's role trusts EC2, by the trust policy naming a service; the cross-account one names none.
    profile = by_member["instanceProfileArn"]
    assert profile["trustedBy"] == ["ec2.amazonaws.com"]
    assert profile["instanceProfile"] is True
    assert profile["title"].startswith("Use an IAM role to grant permissions to applications running on Amazon EC2")
    # Only the member naming an instance profile is named for the rule, which reads the other by its name.
    assert [(m["model"], m["type"], m["member"]) for m in built["roleMembers"]] == [
        ("bedrock-agentcore-control", "LaunchParameters", "instanceProfileArn")]


def test_a_page_whose_layout_changed_is_refused():
    for url, page, message in (
            (API + "API_LaunchParameters.html", entry("LaunchParameters", "other", PROFILE), "has no entry"),
            (f.SAMPLE, sample().replace("## The two roles", "## Roles"), "has no section"),
            (f.SAMPLE, sample(table=TABLE.replace("permissionsConfiguration", "computeConfiguration")),
             "no longer says the operator role is passed"),
            (f.SAMPLE, sample(trust=TRUST.replace("Both must trust", "Both trust")), "gives neither"),
            (f.SAMPLE, sample(trust=TRUST.replace('"Service": "bedrock-agentcore', '"Service": "ec2')),
             "gives neither"),
            (f.EC2_ROLES, EC2_PAGE.replace('{"Service": "ec2.amazonaws.com"}', '{"AWS": "*"}'),
             "gives no trust policy")):
        changed = dict(PAGES, **{url: page})
        with pytest.raises(ValueError, match=message):
            f.build(lambda u: changed[u])


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(lambda url: PAGES[url])
    assert not f.stale(vendored, PAGES)
    assert f.stale(vendored, dict(PAGES, **{f.SAMPLE: sample(trust=TRUST.replace(
        "bedrock-agentcore.amazonaws.com", "runtime-instances.bedrock-agentcore.amazonaws.com"))}))
    assert f.stale(vendored, dict(PAGES, **{API + "API_LaunchParameters.html": entry(
        "LaunchParameters", "instanceProfileArn", PROFILE.replace("If provided", "When given"))}))
