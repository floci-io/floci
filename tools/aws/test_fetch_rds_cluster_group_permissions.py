#!/usr/bin/env python3
"""Tests for fetch_rds_cluster_group_permissions.py, on pages in the Aurora User Guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_rds_cluster_group_permissions as f

CREATE = ('<tr><td tabindex="-1"><code class="code">rds:CreateDBClusterGroup</code></td><td tabindex="-1"><code '
          'class="code">*</code> (the group doesn\'t exist yet). Restrict creates with condition keys such as <code '
          'class="code">aws:RequestTag</code>.</td></tr>')
DELETE = ('<tr><td tabindex="-1"><code class="code">rds:DeleteDBClusterGroup</code>, <code class="code">'
          'rds:ModifyDBClusterGroup</code></td><td tabindex="-1">The group (<code class="code">cluster-group</code>)'
          '</td></tr>')
DESCRIBE = ('<tr><td tabindex="-1"><code class="code">rds:DescribeDBClusterGroups</code></td><td tabindex="-1">The '
            'group, or <code class="code">*</code> to list groups</td></tr>')
HEAD = '<thead><tr><th>Action</th><th>Authorized against</th></tr></thead>'


def page(*rows: str, section: str = "databaseclustergroups-iam-actions", head: str = HEAD) -> str:
    return (f'<div id="main-col-body"><h1 id="databaseclustergroups-iam">IAM and API permissions</h1>'
            f'<h2 id="{section}">Actions, resources, and condition keys</h2><table id="d0e2">{head}{"".join(rows)}'
            f'</table><h2 id="databaseclustergroups-iam-many-resources">Authorization</h2><table>{HEAD}{CREATE}'
            f'</table></div>')


def test_each_row_is_copied_as_it_stands_and_one_authorized_against_any_resource_alone_is_marked():
    assert f.build(page(CREATE, DELETE, DESCRIBE))["authorizedAgainst"] == [
        {"actions": ["rds:CreateDBClusterGroup"],
         "authorizedAgainst": "* (the group doesn't exist yet). Restrict creates with condition keys such as "
                              "aws:RequestTag.", "on": "*"},
        {"actions": ["rds:DeleteDBClusterGroup", "rds:ModifyDBClusterGroup"],
         "authorizedAgainst": "The group (cluster-group)"},
        {"actions": ["rds:DescribeDBClusterGroups"], "authorizedAgainst": "The group, or * to list groups"}]


@pytest.mark.parametrize("rows, section, head, problem", [
    ((CREATE,), "databaseclustergroups-iam-resources", HEAD, "has no section databaseclustergroups-iam-actions"),
    ((CREATE,), "databaseclustergroups-iam-actions", HEAD.replace("Authorized against", "Resource"), "heads its table"),
    ((CREATE.replace("rds:CreateDBClusterGroup", "CreateDBClusterGroup"),), "databaseclustergroups-iam-actions", HEAD,
     "is not RDS actions"),
    ((CREATE.replace("rds:CreateDBClusterGroup</code>", "rds:CreateDBClusterGroup</code> and others"),),
     "databaseclustergroups-iam-actions", HEAD, "is not RDS actions"),
    ((), "databaseclustergroups-iam-actions", HEAD, "has no rows"),
])
def test_a_reworded_page_is_refused(rows, section, head, problem):
    with pytest.raises(ValueError, match=problem):
        f.build(page(*rows, section=section, head=head))


def test_stale_compares_everything_but_the_date():
    built = f.build(page(CREATE, DELETE))
    assert not f.stale(dict(built, _source={"retrieved": "2000-01-01"}), page(CREATE, DELETE))
    assert f.stale(built, page(CREATE.replace("<code class=\"code\">*</code> (the", "The cluster (the"), DELETE))


def test_the_vendored_file_is_what_its_fetcher_writes():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert [row["actions"] for row in vendored["authorizedAgainst"] if row.get("on") == "*"] == [
        ["rds:CreateDBClusterGroup"]]
    assert vendored["_source"]["fetcher"] == "tools/aws/fetch_rds_cluster_group_permissions.py"
