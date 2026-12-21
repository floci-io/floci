#!/usr/bin/env python3
"""Tests for fetch_rds_tag_actions.py, on pages in the Aurora User Guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_rds_tag_actions as f

CREATE = ('<li class="listitem"><p>To create, view, modify, and delete data groups, grant <code class="code">'
          'rds:CreateDataGroup</code>, <code class="code">rds:DescribeDataGroups</code>, <code class="code">'
          'rds:ModifyDataGroup</code>, and <code class="code">rds:DeleteDataGroup</code> on the DB cluster that '
          'contains the data groups.</p></li>')
TAG = ('<li class="listitem"><p>To add tags to a data group, grant <code class="code">rds:AddTagsToResource</code> on '
       '<code class="code">data-group:*</code> and <code class="code">rds:AddTagsToDataGroup</code> on <code '
       'class="code">*</code>.</p></li>')
GRANT = ('grant <code class="code">rds:AddTagsToResource</code> and <code class="code">rds:AddTagsToDataGroup</code> '
         'on <code class="code">*</code>.')
# A later section of the page, whose sentences are not read.
LATER = ('<h2 id="dg-prereq-admin">Mapping the cluster admin user</h2><ul><li><p>To add tags when you create a data '
         'group, grant rds:AddTagsToResource on *.</p></li></ul>')


def tags_on_create(grant: str = GRANT) -> str:
    return f'<li class="listitem"><p>To add tags when you create a data group, {grant}</p></li>'


def page(*items: str, section: str = "dg-prereq-iam") -> str:
    return (f'<div id="main-col-body"><h1 id="aurora-data-groups-prereqs">Prerequisites</h1>'
            f'<h2 id="{section}">Setting up IAM permissions for data groups</h2><ul>{"".join(items)}</ul>{LATER}</div>')


def test_the_create_s_sentences_and_the_tagging_actions_its_tags_need_are_copied_as_they_stand():
    assert f.build(page(CREATE, TAG, tags_on_create()))["operations"] == [{
        "operation": "CreateDataGroup", "tagging": ["rds:AddTagsToResource", "rds:AddTagsToDataGroup"],
        "grantedOn": "*", "sentence": "To add tags when you create a data group, grant rds:AddTagsToResource and "
                    "rds:AddTagsToDataGroup on *.",
        "operationSentence": "To create, view, modify, and delete data groups, grant rds:CreateDataGroup, "
                             "rds:DescribeDataGroups, rds:ModifyDataGroup, and rds:DeleteDataGroup on the DB cluster "
                             "that contains the data groups."}]


def test_a_list_of_three_actions_is_read_whole():
    grant = ('grant rds:AddTagsToResource, rds:AddTagsToDataGroup, and rds:AddTagsToOther on *.')
    assert f.build(page(CREATE, tags_on_create(grant)))["operations"][0]["tagging"] == [
        "rds:AddTagsToResource", "rds:AddTagsToDataGroup", "rds:AddTagsToOther"]


@pytest.mark.parametrize("items, section, problem", [
    ((CREATE, tags_on_create()), "dg-iam", "has no section dg-prereq-iam"),
    ((tags_on_create(),), "dg-prereq-iam", "no longer grants rds:CreateDataGroup"),
    ((CREATE.replace("To create, view", "To view"), tags_on_create()), "dg-prereq-iam",
     "no longer grants rds:CreateDataGroup"),
    ((CREATE, TAG), "dg-prereq-iam", "what adding tags when you create a data group needs"),
    ((CREATE, tags_on_create("grant rds:AddTagsToResource and rds:AddTagsToDataGroup on the DB cluster.")),
     "dg-prereq-iam", "what adding tags when you create a data group needs"),
    ((CREATE, tags_on_create("grant rds:AddTagsToResource or rds:AddTagsToDataGroup on *.")), "dg-prereq-iam",
     "no list of RDS actions"),
    ((CREATE, tags_on_create(), tags_on_create()), "dg-prereq-iam", "in one sentence"),
])
def test_a_reworded_page_is_refused(items, section, problem):
    with pytest.raises(ValueError, match=problem):
        f.build(page(*items, section=section))


def test_stale_compares_everything_but_the_date():
    built = f.build(page(CREATE, tags_on_create()))
    assert not f.stale(dict(built, _source={"retrieved": "2000-01-01"}), page(CREATE, tags_on_create()))
    assert f.stale(built, page(CREATE, tags_on_create("grant rds:AddTagsToResource on *.")))


def test_the_vendored_file_is_what_its_fetcher_writes():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert [entry["operation"] for entry in vendored["operations"]] == list(f.CREATES)
    assert vendored["operations"][0]["tagging"] == ["rds:AddTagsToResource", "rds:AddTagsToDataGroup"]
    assert vendored["operations"][0]["grantedOn"] == "*"
    assert vendored["_source"]["fetcher"] == "tools/aws/fetch_rds_tag_actions.py"
