#!/usr/bin/env python3
"""Tests for fetch_iam_quotas.py."""
from __future__ import annotations

import pytest

import fetch_iam_quotas as f


def table(header: list[str], *rows: list[str]) -> str:
    """A table as the two pages lay one out."""
    head = "".join(f"<th>{cell}</th>" for cell in header)
    body = "".join("<tr>" + "".join(f'<td tabindex="-1">{cell}</td>' for cell in row) + "</tr>" for row in rows)
    return f'<div class="table-container"><table id="t"><thead><tr>{head}</tr></thead>{body}</table></div>'


INLINE = ("You can add as many inline policies as you want to an IAM user, role, or group. But the total aggregate "
          "policy size per entity can't exceed the following limits: <div class=\"itemizedlist\"><ul>"
          "<li><p>User policy size can't exceed 2,048 characters.</p></li>"
          "<li><p>Role policy size can&#8217;t exceed 10,240 characters.</p></li>"
          "<li><p>Group policy size can't exceed 5,120 characters.</p></li></ul></div>"
          '<div class="awsdocs-note"><div class="awsdocs-note-text"><p>IAM doesn\'t count white space when '
          "calculating the size of a policy against\n these limits.</p></div></div>")
MANAGED = ("<p>The size of each managed policy can't exceed 6,144 characters.</p><div class=\"awsdocs-note\"><p>IAM "
           "doesn't count white space when calculating the size of a policy against this limit.</p></div>")
GUIDE = ("<html><body><h2>IAM object quotas</h2>"
         + table(["Resource", "Default quota", "Maximum quota"], ["Roles per account", "1000", "10000"],
                 ["Role trust policy length", "2048 characters", "8192 characters"])
         + "<h2>STS request quotas</h2>"
         + table(["AWS STS operation", "Default request quota (per account, per Region)"],
                 ["GetWebIdentityToken", "200 requests per second"])
         + "<h2>IAM and STS character limits</h2>"
         + table(["Description", "Limit"], ["Alias for an AWS account ID", "3&ndash;63 characters"],
                 ['For <a href="./access_policies_managed-vs-inline.html">inline\n policies</a>', INLINE],
                 ["For customer managed policies", MANAGED], ["Role name", "64 characters"])
         + "</body></html>")
REFERENCE = ("<html><body><h2>Service endpoints</h2>"
             + table(["Region Name", "Region", "Endpoint", "Protocol"], ["US East (Ohio)", "us-east-2",
                                                                         "iam.amazonaws.com", "HTTPS"])
             + "<h2>Service quotas</h2>"
             + table(["Name", "Default", "Adjustable", "Description"],
                     ["Access keys per user", "Each supported Region: 2", "No",
                      "The maximum number of access keys that you can create for an IAM user."],
                     ["Customer managed policies per account", "Each supported Region: 1,500", "\n Yes",
                      "The maximum number of customer managed policies that you can create in this account."])
             + "</body></html>")


def build(guide: str = GUIDE, reference: str = REFERENCE) -> dict:
    return f.build({f.GUIDE: guide, f.REFERENCE: reference}.__getitem__)


def test_every_row_of_every_table_is_copied_as_it_stands():
    built = build()
    assert built["accountQuotas"] == [
        {"name": "Access keys per user", "default": 2, "adjustable": False,
         "description": "The maximum number of access keys that you can create for an IAM user."},
        {"name": "Customer managed policies per account", "default": 1500, "adjustable": True,
         "description": "The maximum number of customer managed policies that you can create in this account."}]
    assert built["automaticIncreases"][1] == {"resource": "Role trust policy length", "default": "2048 characters",
                                              "maximum": "8192 characters"}
    assert built["stsRequestQuotas"] == [{"operation": "GetWebIdentityToken", "quota": "200 requests per second"}]
    assert [row["description"] for row in built["characterLimits"]] == [
        "Alias for an AWS account ID", "For inline policies", "For customer managed policies", "Role name"]
    assert built["characterLimits"][0]["limit"] == "3\u201363 characters"


def test_the_inline_policy_sizes_are_read_by_the_entity_each_names_with_the_white_space_note():
    assert build()["inlinePolicySizes"] == {
        "limit": "For inline policies",
        "sentences": ["User policy size can't exceed 2,048 characters.",
                      "Role policy size can\u2019t exceed 10,240 characters.",
                      "Group policy size can't exceed 5,120 characters."],
        "sizes": {"user": 2048, "role": 10240, "group": 5120},
        "whiteSpace": {"sentence": "IAM doesn't count white space when calculating the size of a policy against "
                                   "these limits.", "counted": False}}


def test_a_note_saying_white_space_counts_is_read_so():
    sizes = build(GUIDE.replace("IAM doesn't count white space", "IAM counts white space"))["inlinePolicySizes"]
    assert sizes["whiteSpace"]["counted"] is True


@pytest.mark.parametrize("guide, reference, message", [
    (GUIDE.replace("<th>Limit</th>", "<th>Maximum</th>"), REFERENCE, "tables with the columns"),
    (GUIDE, REFERENCE.replace("<th>Adjustable</th>", "<th>Raisable</th>"), "tables with the columns"),
    (GUIDE, REFERENCE.replace("Each supported Region: 2", "2 per user"), "a default of '2 per user'"),
    (GUIDE, REFERENCE.replace("<td tabindex=\"-1\">No</td>", "<td tabindex=\"-1\">Sometimes</td>"),
     "'Sometimes' as adjustable"),
    (GUIDE.replace("User policy size can't exceed 2,048", "User policy size can be at most 2,048"), REFERENCE,
     "speaking of a policy size"),
    (GUIDE.replace("IAM doesn't count white space", "White space is not counted"), REFERENCE,
     "notes on white space"),
    (GUIDE.replace("User policy size can't exceed 2,048 characters.", "Users get 2,048 characters.")
     .replace("Role policy size can&#8217;t exceed 10,240 characters.", "Roles get 10,240 characters.")
     .replace("Group policy size can't exceed 5,120 characters.", "Groups get 5,120 characters."), REFERENCE,
     "in 0 character limits"),
    (GUIDE.replace('<td tabindex="-1">Role name</td>', ""), REFERENCE, "gives a row"),
    (GUIDE.replace("User policy size can't exceed 2,048 characters.", "Users get 2,048 characters."), REFERENCE,
     "in words this does not read"),
    (GUIDE.replace("Group policy size can't exceed 5,120", "User policy size can't exceed 5,120"), REFERENCE,
     "giving 2 entities"),
])
def test_a_changed_page_is_refused(guide, reference, message):
    with pytest.raises(ValueError, match=message):
        build(guide, reference)


def test_verify_finds_a_page_that_changed_but_not_a_new_date():
    vendored = build()
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, {f.GUIDE: GUIDE, f.REFERENCE: REFERENCE})
    assert f.stale(vendored, {f.GUIDE: GUIDE.replace("10,240", "12,288"), f.REFERENCE: REFERENCE})
    assert f.stale(vendored, {f.GUIDE: GUIDE, f.REFERENCE: REFERENCE.replace("Region: 2<", "Region: 3<")})
