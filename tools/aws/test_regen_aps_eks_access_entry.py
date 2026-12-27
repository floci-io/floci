#!/usr/bin/env python3
"""Tests for regen_aps_eks_access_entry.py, on a page in the AMP user guide's markup."""
from __future__ import annotations

import json

import pytest

import regen_aps_eks_access_entry as r

KNOWN = {"API", "API_AND_CONFIG_MAP", "CONFIG_MAP"}
MODES = ('The cluster authentication mode must be set to either\n                        '
         '<code class="code">API</code> or <code class="code">API_AND_CONFIG_MAP</code>. This is viewable')
POLICY = ('<span>{</span>\n    "rules": [\n        <span>{</span>\n            "effect": "allow",\n'
          '            "apiGroups": [\n                ""\n            ],\n            "resources": [\n'
          '                "nodes",\n                "nodes/metrics"\n            ],\n'
          '            "verbs": [\n                "get",\n                "list"\n            ]\n        },\n'
          '        <span>{</span>\n            "effect": "allow",\n            "nonResourceURLs": [\n'
          '                "/metrics"\n            ],\n            "verbs": [\n                "get"\n'
          '            ]\n        }\n    ]\n}')


def page(modes: str = MODES, policy: str = POLICY, heading: str = "<p><b>Access entry policy created</b></p>",
         section_id: str = r.SECTION_ID) -> str:
    return ('<html><body><div id="main-col-body"><h2 id="AMP-collector-eks">Configure Amazon EKS</h2>'
            '<pre class="programlisting"><code class="">{"rules": []}</code></pre>'
            f'<h3 id="{section_id}">Configure Amazon EKS for scraper access with access entries</h3>'
            f'<p>The Amazon EKS cluster that you are scraping must be configured to allow API\n authentication. {modes}'
            ' in the Amazon EKS console.</p>'
            f'{heading}<p>When you create a scraper ..., it generates the following policy.</p>'
            '<pre class="programlisting"><div class="code-btn-container"><div class="btn-copy-code" title="Copy">'
            '<awsui-icon name="copy"></awsui-icon></div></div><!--DEBUG: cli ()-->'
            f'<code class="">{policy}</code></pre>'
            '<h3 id="AMP-collector-eks-manual-setup">Manually configuring</h3>'
            '<p>The cluster authentication mode must be set to either <code>CONFIG_MAP</code> or <code>API</code>.</p>'
            '<pre><code>{"rules": [{"effect": "allow", "resources": ["secrets"], "verbs": ["get"]}]}</code></pre>'
            '</div><div id="main-col-footer"></div></body></html>')


def built(markup: str = None) -> dict:
    return r.build(page() if markup is None else markup, KNOWN, "botocore test")


def test_the_modes_and_the_policy_of_the_section_are_copied():
    document = built()
    assert document["authenticationModes"] == ["API", "API_AND_CONFIG_MAP"]
    assert document["accessEntryPolicy"] == {"rules": [
        {"effect": "allow", "apiGroups": [""], "resources": ["nodes", "nodes/metrics"], "verbs": ["get", "list"]},
        {"effect": "allow", "nonResourceURLs": ["/metrics"], "verbs": ["get"]}]}


def test_a_list_of_three_modes_is_read_whole():
    three = page(modes="The cluster authentication mode must be set to either <code>API</code>, "
                       "<code>CONFIG_MAP</code>, or <code>API_AND_CONFIG_MAP</code>.")
    assert built(three)["authenticationModes"] == ["API", "CONFIG_MAP", "API_AND_CONFIG_MAP"]


@pytest.mark.parametrize("markup, problem", [
    (page(section_id="AMP-collector-eks-setup"), "has no section"),
    (page(modes="The cluster must allow API authentication."), "which authentication modes"),
    (page(modes="The cluster authentication mode must be set to either <code>API</code> or <code>IAM</code>."),
     r"\['IAM'\], which botocore's EKS model doesn't have"),
    (page(heading="<p><b>Example policy</b></p>"), "has no access entry policy"),
    (page(policy="rules: []"), "is not JSON"),
    (page(policy='{"rules": []}'), "has no rules"),
    (page(policy='{"rules": [{"effect": "allow", "verbs": ["get"]}, "get"]}'), "has a rule 1 that is not an object"),
    (page(policy='{"rules": [{}]}'), "has a rule 0 that is not an object"),
])
def test_a_reworded_page_is_refused(markup, problem):
    with pytest.raises(ValueError, match=problem):
        built(markup)


def test_stale_compares_the_modes_and_the_policy_only():
    document = built()
    assert not r.stale(dict(document, _source={"retrieved": "2000-01-01"}), built())
    assert r.stale(document, built(page(modes="The cluster authentication mode must be set to either "
                                              "<code>API</code> or <code>CONFIG_MAP</code>.")))
    assert r.stale(document, built(page(policy=POLICY.replace('"list"', '"watch"'))))


def test_check_names_a_file_without_modes_or_rules():
    assert r.check(built()) == []
    assert r.check({}) == ["authenticationModes is not a list of authentication modes",
                           "the access entry policy has no rules"]
    assert r.check(dict(built(), authenticationModes=["api"])) == [
        "authenticationModes is not a list of authentication modes"]


def test_the_command_writes_and_verifies_the_file(tmp_path):
    output = tmp_path / "aps-eks-access-entry.json"
    fetch = lambda url: page()
    modes = lambda data: (KNOWN, "botocore test")
    assert r.main(["--output", str(output)], fetch=fetch, modes=modes) == 0
    assert json.loads(output.read_text(encoding="utf-8"))["authenticationModes"] == ["API", "API_AND_CONFIG_MAP"]
    assert r.main(["--output", str(output), "--check"]) == 0
    assert r.main(["--output", str(output), "--verify"], fetch=fetch, modes=modes) == 0
    reworded = lambda url: page(policy=POLICY.replace('"list"', '"watch"'))
    assert r.main(["--output", str(output), "--verify"], fetch=reworded, modes=modes) == 1


def test_the_rendered_file_reads_back_as_built():
    document = built()
    assert json.loads(r.render(document)) == document


def test_the_vendored_file_is_what_its_generator_writes():
    vendored = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    assert r.check(vendored) == []
    assert r.render(vendored) == r.OUTPUT.read_text(encoding="utf-8")
    assert vendored["_source"]["generator"] == "tools/aws/regen_aps_eks_access_entry.py"
    assert vendored["authenticationModes"] == ["API", "API_AND_CONFIG_MAP"]
