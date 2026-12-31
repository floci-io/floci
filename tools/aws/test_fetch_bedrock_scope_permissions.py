#!/usr/bin/env python3
"""Tests for fetch_bedrock_scope_permissions.py, on pages in the Amazon Bedrock user guide's and API reference's
markup."""
from __future__ import annotations

import json

import pytest

import fetch_bedrock_scope_permissions as f
import vendored_sources

PREREQUISITE = ('<p>For organization scope, an organization in AWS Organizations with all features\n    enabled, and '
                'access to its management account or to an account registered as\n    a delegated administrator for '
                'Amazon Bedrock. The caller needs permission for\n    <code class="code">'
                'organizations:DescribeOrganization</code>. A caller in a delegated\n    administrator account also '
                'needs permission for\n    <code class="code">organizations:ListDelegatedAdministrators</code>. '
                'For more\n    information, see <a href="https://docs.aws.amazon.com/organizations/latest/userguide/'
                'orgs_integrate_delegated_admin.html">Delegated administrator for AWS services that work with\n    '
                'Organizations</a> in the <em>AWS Organizations User Guide</em>.</p>')
OPERATIONS = ["ListTrustedAccessPrograms", "StartTrustedAccessProgramOrganizationApplication",
              "PutTrustedAccessProgramOrganizationEnrollment"]
APPLICATION = ("<p>Prepare a provider application handoff for the calling account's current organization.\n"
               "Requires operation permission and management-account or Bedrock-specific\n"
               "delegated-administrator authority. This does not submit an application.</p>")
ENROLLMENT = ("<p>Sets the current organization's enrollment preference for a trusted access program.\n"
              "The organization and payer account are derived from the authenticated context. Every write\n"
              "requires operation permission and management-account or Bedrock-specific\n"
              "delegated-administrator authority. Account approval alone is insufficient.</p>")
ORGANIZATION = ('<code class="code">bedrock:*OrganizationDataRetentionStorage</code>, plus\n<code class="code">'
                'organizations:DescribeOrganization</code> on\n<code class="code">*</code>. A delegated administrator '
                'also needs\n<code class="code">organizations:ListDelegatedAdministrators</code> on\n'
                '<code class="code">*</code>.')
PROJECT = ('<code class="code">bedrock:*ProjectDataRetentionStorage</code>,\n<code class="code">'
           'bedrock:UpdateProject</code>, and\n<code class="code">bedrock:GetProject</code> on the project ARN')
PROGRAMS = ["anthropic-efs-enterprise-data-controls.html", "openai-private-safety-processing.html"]


def programs_page(prerequisite: str = PREREQUISITE, operations: list[str] | None = None) -> str:
    rows = "".join(f'<tr>\n<td tabindex="-1"><a href="{f.API}API_{operation}.html">{operation}</a></td>\n'
                   f'<td tabindex="-1"><code class="code">trusted-access-program/*</code></td>\n'
                   f'<td tabindex="-1">None</td>\n</tr>' for operation in (operations or OPERATIONS))
    return (f'<html><body>{prerequisite}<table id="d0e3"><thead>\n<tr>\n<th>Operation</th>\n<th>Resources</th>\n'
            f'<th>Condition keys</th>\n</tr>\n</thead>{rows}</table></body></html>')


def storage_page(provider: str, organization: str = ORGANIZATION, project: str | None = None) -> str:
    rows = [("Account", f'<code class="code">bedrock:*AccountDataRetentionStorage</code>',
             f"/v1/data_retention/storage/{provider}"),
            ("Organization", organization, f"/v1/data_retention/organization-storage/{provider}"),
            ("Project", project or '<code class="code">bedrock:*ProjectDataRetentionStorage</code>',
             f"/v1/projects/<span>{{</span>projectIdentifier}}/data_retention/storage/{provider}")]
    body = "".join(f'\n<tr>\n<td tabindex="-1">{scope}</td>\n<td tabindex="-1">{cell}</td>\n'
                   f'<td tabindex="-1"><code class="code">{path}</code></td>\n</tr>' for scope, cell, path in rows)
    return (f'<html><body><table id="d0e5"><thead>\n<tr>\n<th>Scope</th>\n<th>Caller permissions</th>\n'
            f'<th>Storage path</th>\n</tr>\n</thead>{body}</table></body></html>')


def toc(programs: list[str] = PROGRAMS) -> str:
    return json.dumps({"contents": [{"title": "Security", "href": "security.html", "contents": [
        {"title": "Trusted access programs", "href": f.PROGRAMS,
         "contents": [{"title": program, "href": program} for program in programs]}]}]})


def pages(**changed: str) -> dict[str, str]:
    found = {
        f.PROGRAMS_PAGE: programs_page(),
        f.TOC_PAGE: toc(),
        f"{f.API}API_ListTrustedAccessPrograms.html": "<p>Lists the trusted access programs.</p>",
        f"{f.API}API_StartTrustedAccessProgramOrganizationApplication.html": APPLICATION,
        f"{f.API}API_PutTrustedAccessProgramOrganizationEnrollment.html": ENROLLMENT,
        f.GUIDE + PROGRAMS[0]: storage_page("anthropic"),
        f.GUIDE + PROGRAMS[1]: storage_page("openai", project=PROJECT),
    }
    return {**found, **changed}


def test_the_organization_scope_is_copied_with_its_actions_and_each_operation_saying_it_needs_that_authority():
    built = f.build(pages().__getitem__)
    assert built["_source"]["pages"] == [f.PROGRAMS_PAGE, f.TOC_PAGE]
    assert built["_source"]["fetcher"] == "tools/aws/fetch_bedrock_scope_permissions.py"
    assert built["organizationScope"] == {
        "page": f.PROGRAMS_PAGE,
        "sentences": [f.SCOPE_SENTENCE, "The caller needs permission for organizations:DescribeOrganization.",
                      "A caller in a delegated administrator account also needs permission for "
                      "organizations:ListDelegatedAdministrators."],
        "action": "organizations:DescribeOrganization",
        "delegatedAdministrator": "organizations:ListDelegatedAdministrators",
        # ListTrustedAccessPrograms says no such thing, and is not copied.
        "operations": [
            {"operation": "StartTrustedAccessProgramOrganizationApplication",
             "sentence": "Requires operation permission and management-account or Bedrock-specific "
                         "delegated-administrator authority."},
            {"operation": "PutTrustedAccessProgramOrganizationEnrollment",
             "sentence": "Every write requires operation permission and management-account or Bedrock-specific "
                         "delegated-administrator authority."},
        ],
    }


def test_each_row_of_each_program_pages_caller_permissions_is_copied_as_it_stands():
    rows = f.build(pages().__getitem__)["storage"]
    assert [(row["page"], row["scope"]) for row in rows] == [
        (f.GUIDE + PROGRAMS[0], "Account"), (f.GUIDE + PROGRAMS[0], "Organization"),
        (f.GUIDE + PROGRAMS[0], "Project"), (f.GUIDE + PROGRAMS[1], "Account"),
        (f.GUIDE + PROGRAMS[1], "Organization"), (f.GUIDE + PROGRAMS[1], "Project")]
    assert rows[1] == {
        "page": f.GUIDE + PROGRAMS[0], "scope": "Organization",
        "permissions": "bedrock:*OrganizationDataRetentionStorage, plus organizations:DescribeOrganization on *. A "
                       "delegated administrator also needs organizations:ListDelegatedAdministrators on *.",
        "own": "bedrock:*OrganizationDataRetentionStorage", "also": ["organizations:DescribeOrganization"],
        "where": {"on": "*"},
        "delegatedAdministrator": [{"action": "organizations:ListDelegatedAdministrators", "on": "*"}],
        "path": "/v1/data_retention/organization-storage/anthropic"}
    # The Anthropic program's project needs its own actions only; the OpenAI program's two others on the project.
    assert rows[2]["also"] == [] and "where" not in rows[2]
    assert rows[5] == {
        "page": f.GUIDE + PROGRAMS[1], "scope": "Project",
        "permissions": "bedrock:*ProjectDataRetentionStorage, bedrock:UpdateProject, and bedrock:GetProject on the "
                       "project ARN",
        "own": "bedrock:*ProjectDataRetentionStorage", "also": ["bedrock:UpdateProject", "bedrock:GetProject"],
        "where": {"on": "type", "type": "project"}, "delegatedAdministrator": [],
        "path": "/v1/projects/{projectIdentifier}/data_retention/storage/openai"}


@pytest.mark.parametrize("changed, message", [
    ({f.PROGRAMS_PAGE: programs_page(PREREQUISITE.replace("The caller needs", "Callers need"))}, "does not read"),
    ({f.PROGRAMS_PAGE: programs_page(PREREQUISITE.replace("For organization scope", "For organizations"))},
     "0 prerequisites"),
    ({f.PROGRAMS_PAGE: programs_page(PREREQUISITE + PREREQUISITE)}, "2 prerequisites"),
    ({f.PROGRAMS_PAGE: programs_page().replace(f'{f.API}API_ListTrustedAccessPrograms.html', "#list")},
     "without linking"),
    ({f.PROGRAMS_PAGE: "<html><body>" + PREREQUISITE + "</body></html>"}, "no table of operations"),
    ({f"{f.API}API_StartTrustedAccessProgramOrganizationApplication.html":
      APPLICATION.replace("Requires operation permission and", "Requires")}, "does not read"),
    ({f"{f.API}API_StartTrustedAccessProgramOrganizationApplication.html": "<p>Prepares an application.</p>",
      f"{f.API}API_PutTrustedAccessProgramOrganizationEnrollment.html": "<p>Sets a preference.</p>"},
     "their wording changed"),
    ({f.TOC_PAGE: json.dumps({"contents": []})}, "lists no"),
    ({f.TOC_PAGE: toc([])}, "no program page"),
    ({f.GUIDE + PROGRAMS[0]: storage_page("anthropic", ORGANIZATION.replace(" on\n<code class=\"code\">*</code>. A",
                                                                            ". A"))}, "without saying"),
    ({f.GUIDE + PROGRAMS[0]: storage_page("anthropic", ORGANIZATION.replace("A delegated administrator also needs",
                                                                            "Delegated administrators need"))},
     "does not read"),
    ({f.GUIDE + PROGRAMS[1]: storage_page("openai", project=PROJECT.replace("the project ARN", "the project"))},
     "does not read"),
])
def test_a_page_whose_wording_or_layout_changed_is_refused(changed, message):
    with pytest.raises(ValueError, match=message):
        f.build(pages(**changed).__getitem__)


def test_the_file_is_stale_when_a_page_says_something_else():
    vendored = f.build(pages().__getitem__)
    assert not f.stale(vendored, pages())
    assert f.stale(vendored, pages(**{f.TOC_PAGE: toc(PROGRAMS[:1])}))
    assert f.stale(vendored, pages(**{f.GUIDE + PROGRAMS[1]: storage_page("openai")}))
    # The date it was read on alone is no change.
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, pages())


def test_verify_fails_on_a_stale_file_and_cannot_run_without_the_pages(tmp_path, monkeypatch, capsys):
    served = pages()
    output = tmp_path / "bedrock-scope-permissions.json"
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(vendored_sources, "REPO_ROOT", tmp_path)
    assert f.main([], fetch=served.__getitem__) == 0
    assert len(json.loads(output.read_text(encoding="utf-8"))["storage"]) == 6
    assert f.main(["--verify"], fetch=served.__getitem__) == 0
    served[f.GUIDE + PROGRAMS[1]] = storage_page("openai")
    assert f.main(["--verify"], fetch=served.__getitem__) == 1

    def unreachable(url: str) -> str:
        raise OSError("unreachable")
    assert f.main(["--verify"], fetch=unreachable) == 2
    assert "could not read the Amazon Bedrock user guide" in capsys.readouterr().err
