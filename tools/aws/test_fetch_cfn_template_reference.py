#!/usr/bin/env python3
"""Tests for fetch_cfn_template_reference.py, on pages in the AWS CloudFormation Template Reference's markup."""
from __future__ import annotations

import json

import pytest

import fetch_cfn_template_reference as f

FUNCTION = f.GUIDE + "intrinsic-function-reference-getstackoutput.html"
OTHER = f.GUIDE + "intrinsic-function-reference-join.html"
FUNCTION_PAGE = (
    '<div id="main-col-body"><h1 class="topictitle" id="intrinsic-function-reference-getstackoutput">Fn::GetStackOutput'
    '</h1><h2 id="parameters">Parameters</h2><div class="variablelist"><dl><dt>RoleArn</dt><dd><p>The ARN of an IAM '
    'role with <code class="code">cloudformation:DescribeStacks</code> permissions on the referenced stack. This role '
    'must be '
    "assumable by the execution role of the stack being created or updated. Defaults to the execution role of the "
    "current stack.</p></dd></dl></div></div><awsdocs-copyright></awsdocs-copyright>")
OTHER_PAGE = '<div id="main-col-body"><p>Fn::Join appends a set of values into a single value.</p></div>'
PAGES = {FUNCTION: FUNCTION_PAGE, OTHER: OTHER_PAGE}
TOC = json.dumps({"contents": [
    {"title": "Fn::GetStackOutput", "href": "intrinsic-function-reference-getstackoutput.html"},
    {"title": "Fn::Join", "href": "intrinsic-function-reference-join.html"}]})


def test_the_action_a_get_stack_output_role_must_be_allowed_is_what_the_function_page_says():
    built = f.build(PAGES)

    assert built["getStackOutput"] == {
        "page": FUNCTION, "action": "cloudformation:DescribeStacks",
        "sentence": "The ARN of an IAM role with cloudformation:DescribeStacks permissions on the referenced stack. "
                    "This role must be assumable by the execution role of the stack being created or updated."}
    assert [statement["page"] for statement in built["corpus"]["statements"]].count(OTHER) == 1
    assert built["_source"]["pages"] == [f.GUIDE + "toc-contents.json"]


@pytest.mark.parametrize("said, reworded", [
    ("permissions on the referenced stack", "permissions on the stack"),
    ('<code class="code">cloudformation:DescribeStacks</code>', "cloudformation:DescribeStacks"),
    ("must be assumable by the execution role", "must be trusted by the execution role"),
])
def test_a_guide_wording_it_otherwise_is_refused(said, reworded):
    assert said in FUNCTION_PAGE
    with pytest.raises(ValueError, match="not one naming it in code"):
        f.build({**PAGES, FUNCTION: FUNCTION_PAGE.replace(said, reworded)})


def test_the_whole_guide_is_fetched_by_its_table_of_contents(tmp_path, monkeypatch):
    served = {f.GUIDE + "toc-contents.json": TOC, **PAGES}
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "cfn-template-reference.json")
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)

    assert f.main([], fetch=served.__getitem__) == 0
    assert json.loads(f.OUTPUT.read_text(encoding="utf-8"))["getStackOutput"] == f.build(PAGES)["getStackOutput"]
    assert f.main(["--verify"], fetch=served.__getitem__) == 0
    changed = {**served, FUNCTION: FUNCTION_PAGE.replace("DescribeStacks", "ListStacks")}
    assert f.main(["--verify"], fetch=changed.__getitem__) == 1


def test_stale_reads_the_fields_and_not_the_date():
    built = f.build(PAGES)
    vendored = json.loads(json.dumps({**built, "_source": {**built["_source"], "retrieved": "2000-01-01"}}))

    assert not f.stale(vendored, PAGES)
    assert f.stale({**vendored, "getStackOutput": {}}, PAGES)


def test_the_vendored_file_is_what_its_fetcher_writes():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))

    assert vendored["_source"]["fetcher"] == "tools/aws/fetch_cfn_template_reference.py"
    assert vendored["getStackOutput"]["action"] == "cloudformation:DescribeStacks"
