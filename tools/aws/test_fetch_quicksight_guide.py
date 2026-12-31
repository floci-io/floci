#!/usr/bin/env python3
"""Tests for fetch_quicksight_guide.py, on pages in the Amazon Quick Sight Developer Guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_quicksight_guide as f

UPDATE = f.GUIDE + "update-dashboard-permissions.html"
DESCRIBE = f.GUIDE + "describe-dashboard-permissions.html"
USER = "arn:aws:quicksight:us-east-1:555555555555:user/default/USERNAME"
GRANTED = "quicksight:DescribeDashboard,quicksight:QueryDashboard,quicksight:ListDashboardVersions"


def command(name: str, options: str) -> str:
    return f"aws quicksight {name} \n    --aws-account-id 555555555555 \n    --dashboard-id DASHBOARDID \n{options}"


def page(lead: str, *commands: str) -> str:
    blocks = "".join(f'<div class="programlisting"><pre class="programlisting"><code class="bash">{text}</code></pre>'
                     '</div>' for text in commands)
    return (f'<div id="main-col-body"><h1 id="t">Dashboard permissions</h1><p>{lead}</p>{blocks}</div>'
            '<awsdocs-copyright></awsdocs-copyright>')


GRANT = command("update-dashboard-permissions",
                f"    --grant-permissions Principal={USER},Actions={GRANTED}\n"
                f"    --revoke-permissions Principal={USER},Actions={GRANTED}")
PAGES = {DESCRIBE: page(f.EXAMPLE_LEAD, command("describe-dashboard-permissions", "")),
         UPDATE: page(f.EXAMPLE_LEAD, GRANT)}


def test_the_dashboard_grant_is_what_the_guides_example_of_update_dashboard_permissions_grants_a_user():
    built = f.build(PAGES)

    assert built["dashboardGrant"] == {
        "page": UPDATE, "lead": f.EXAMPLE_LEAD, "command": "aws quicksight update-dashboard-permissions",
        "principal": USER,
        "actions": ["quicksight:DescribeDashboard", "quicksight:QueryDashboard", "quicksight:ListDashboardVersions"]}
    assert built["_source"]["pages"] == [f.GUIDE + "toc-contents.json"]
    assert [entry["page"] for entry in built["corpus"]["blocks"]] == [DESCRIBE, UPDATE]


def test_a_guide_leading_the_example_otherwise_is_refused():
    with pytest.raises(ValueError, match="gives 0 examples"):
        f.build({UPDATE: page("For example:", GRANT)})


def test_several_examples_or_a_command_granting_nothing_is_refused():
    with pytest.raises(ValueError, match="gives 2 examples"):
        f.build({UPDATE: page(f.EXAMPLE_LEAD, GRANT, GRANT)})
    with pytest.raises(ValueError, match="with 0 grants"):
        f.build({UPDATE: page(f.EXAMPLE_LEAD, command("update-dashboard-permissions", "    --revoke-permissions x"))})


def test_a_grant_naming_no_action_is_refused():
    with pytest.raises(ValueError, match="not actions"):
        f.build({UPDATE: page(f.EXAMPLE_LEAD, GRANT.replace(GRANTED, "DescribeDashboard", 1))})


def test_a_vendored_file_is_stale_only_when_the_guide_gives_something_else():
    vendored = json.loads(json.dumps(f.build(PAGES)))
    vendored["_source"]["retrieved"] = "2000-01-01"
    changed = page(f.EXAMPLE_LEAD, GRANT.replace("quicksight:QueryDashboard,", "", 1))

    assert not f.stale(vendored, PAGES)
    assert f.stale(vendored, {**PAGES, UPDATE: changed})


def test_main_fetches_every_page_the_table_of_contents_lists(tmp_path, monkeypatch):
    toc = json.dumps({"contents": [{"href": url.removeprefix(f.GUIDE)} for url in PAGES]})
    served = {f.GUIDE + "toc-contents.json": toc, **PAGES}
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "quicksight-guide.json")
    monkeypatch.setattr(f, "REPO_ROOT", tmp_path)

    assert f.main([], fetch=served.__getitem__) == 0
    assert f.main(["--verify"], fetch=served.__getitem__) == 0
