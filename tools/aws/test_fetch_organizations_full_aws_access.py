#!/usr/bin/env python3
"""Tests for fetch_organizations_full_aws_access.py, on pages in the layout of the Organizations guide's."""

from __future__ import annotations

import json

import pytest

import fetch_organizations_full_aws_access as f

MANAGED = {"Arn": "arn:aws:organizations::aws:policy/service_control_policy/p-FullAWSAccess", "AwsManaged": True,
           "Description": "Allows access to every operation", "Id": "p-FullAWSAccess", "Name": "FullAWSAccess",
           "Type": "SERVICE_CONTROL_POLICY"}
OWN = {**MANAGED, "Id": "p-examplepolicyid111", "Name": "AllowAllS3Actions", "AwsManaged": False}
EVALUATION = ("<p>AWS Organizations attaches an AWS managed SCP named <a href='x'><b>FullAWSAccess</b></a> to every root, "
              "OU and account when\n it's created. This policy allows all services and actions. You can replace it.</p>")
SYNTAX = ("""<pre><code>    "Statement": <span>{</span> "Effect": "Allow", "Action": "s3:*", "Resource": "*" }</code></pre>
<p>The following example includes two statements. The first statement allows all actions, while the
   second denies any EC2 actions.</p>
<pre class="programlisting"><code class="">    "Statement": [
        <span>{</span> "Effect": "Allow", "Action": "*", "Resource": "*" },
        <span>{</span> "Effect": "Deny", "Action": "ec2:*", "Resource": "*" }
    ]</code></pre>
<p>Every SCP must include a <code>Version</code> element with the value
   <code class="code">"2012-10-17"</code>. This is the same version value.</p>""")


def pages(policies: tuple[dict, ...] = (OWN, MANAGED), evaluation: str = EVALUATION, syntax: str = SYNTAX):
    examples = {"examples": {"ListPolicies": [{"output": {"Policies": list(policies)}}]}}
    return {f.examples_url(): json.dumps(examples), f.EVALUATION: evaluation, f.SYNTAX: syntax}.__getitem__


def test_the_policy_aws_manages_has_the_document_the_guide_prints_for_allowing_all_actions():
    built = f.build(pages())

    assert built["policy"] == {name: value for name, value in MANAGED.items() if name != "AwsManaged"}
    assert built["document"] == {"Version": "2012-10-17",
                                 "Statement": [{"Effect": "Allow", "Action": "*", "Resource": "*"}]}


@pytest.mark.parametrize("changed, message", [
    ({"policies": (OWN,)}, "answers ListPolicies with 0 policies AWS manages"),
    ({"policies": (MANAGED, MANAGED)}, "answers ListPolicies with 2 policies AWS manages"),
    ({"policies": ({**MANAGED, "Name": "Other"},)}, "no longer says the policy Other allows"),
    ({"evaluation": EVALUATION.replace("all services and", "some")}, "no longer says the policy FullAWSAccess allows"),
    ({"syntax": SYNTAX.replace("allows all actions", "allows some")}, "no longer prints a statement allowing all"),
    ({"syntax": SYNTAX.replace("Every SCP", "An SCP")}, "or the version of an SCP"),
    ({"syntax": SYNTAX.replace('"Statement": [', '"Statement": ')}, "no longer prints a list of statements"),
    ({"syntax": SYNTAX.replace('"Effect": "Allow", "Action": "*"', '"Effect": "Deny", "Action": "*"')},
     "not two statements whose first allows"),
])
def test_refuses_a_page_that_no_longer_gives_what_is_read(changed, message):
    with pytest.raises(ValueError, match=message):
        f.build(pages(**changed))


def test_writes_the_file_then_verifies_it(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "organizations-full-aws-access.json")
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)

    assert f.main([], fetch=pages()) == 0
    assert f.main(["--verify"], fetch=pages()) == 0
    changed = SYNTAX.replace("2012-10-17", "2030-01-01")
    assert f.main(["--verify"], fetch=pages(syntax=changed)) == 1
    assert "no longer matches" in capsys.readouterr().err
