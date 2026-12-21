#!/usr/bin/env python3
"""Tests for fetch_sts_web_identity_session_claims.py, on pages in the AWS STS API reference's and the IAM User Guide's
markup."""
from __future__ import annotations

import json

import pytest

import fetch_sts_web_identity_session_claims as f

NAME = [
    "Your identity provider can name the session instead, by including the "
    "<code class=\"code\">https://aws.amazon.com/role_session_name</code> claim in the identity token. When the token "
    "carries that claim, its value names the session; otherwise the <code class=\"code\">RoleSessionName</code> "
    "parameter names it. You must supply one or the other, and if you supply both they must match exactly, including "
    "letter case. AWS STS returns <code class=\"code\">ValidationError</code> when the request omits the "
    "<code class=\"code\">RoleSessionName</code> parameter and the token carries no "
    "<code class=\"code\">role_session_name</code> claim, or when the two disagree.",
    "The <code class=\"code\">role_session_name</code> claim must meet the same length and character constraints as "
    "the <code class=\"code\">RoleSessionName</code> parameter. AWS STS returns "
    "<code class=\"code\">InvalidIdentityToken</code> when the claim falls outside them.",
]
DURATION = [
    "Your identity provider can limit the session instead, by including the "
    "<code class=\"code\">https://aws.amazon.com/session_duration</code> claim in the identity token. When the token "
    "carries that claim, AWS STS uses the lower of the claim and the duration the request asks for, so the "
    "<code class=\"code\">session_duration</code> claim can shorten a session but never lengthen one. Because this "
    "operation defaults to one hour, a claim above 3600 has no effect on a request that omits the "
    "<code class=\"code\">DurationSeconds</code> parameter.",
    "The <code class=\"code\">session_duration</code> claim must be a whole number of seconds from 900 seconds "
    "(15 minutes) to 43200 seconds (12 hours), supplied either as a JSON number or as a numeric string. AWS STS "
    "returns <code class=\"code\">InvalidIdentityToken</code> when the claim falls outside that range or is not a "
    "whole number.",
]

ROLE = [
    "Your identity provider can limit which roles you can assume, by including the "
    "<code class=\"code\">https://aws.amazon.com/roles</code> claim in the identity token. When the token carries that "
    "claim, the claim's list of role ARNs must include the value of this parameter. Otherwise, AWS STS returns "
    "<code class=\"code\">InvalidIdentityToken</code>. When the token does not carry the claim, only the role's trust "
    "policy limits which roles you can assume. When the claim authorizes the role, AWS STS sets the "
    "<code class=\"code\">sts:RoleAuthorizedByIdp</code> condition key to <code class=\"code\">true</code> for the "
    "request.",
]
ARRAY = ('"https://aws.amazon.com/roles": [\n  "arn:aws:iam::111122223333:role/RoleA",\n'
         '  "arn:aws:iam::111122223333:role/RoleB"\n]')
DELIMITED = '"https://aws.amazon.com/roles": "arn:aws:iam::111122223333:role/RoleA;arn:aws:iam::111122223333:role/RoleB"'
AUTHORIZED = ("The value is <code class=\"code\">true</code> when the token includes the "
              "<code class=\"code\">https://aws.amazon.com/roles</code> claim and the requested role ARN matches a "
              "value in the claim.")
UNCLAIMED = "The value is <code class=\"code\">false</code> when the token does not include the claim."
REFUSED = ("When the token includes the claim but the requested role ARN does not match a value in the claim, the "
           "<code class=\"code\">AssumeRoleWithWebIdentity</code> call returns an "
           "<code class=\"code\">InvalidIdentityToken</code> error.")


def guide(term: str = "sts:RoleAuthorizedByIdp", array: str = ARRAY, delimited: str = DELIMITED,
          delimited_label: str = "Semicolon-delimited string:", authorized: str = AUTHORIZED,
          unclaimed: str = UNCLAIMED, refused: str = REFUSED) -> str:
    def pre(code: str) -> str:
        return (f'<pre class="programlisting"><div class="code-btn-container"></div><!--DEBUG: cli ()-->'
                f'<code class="">{code}</code></pre>')
    return (f'<dl><dt><b><span class="term"><div id="ck_other"></div>sts:Other</span></b></dt><dd><p>Other.</p></dd>'
            f'<dt><b><span class="term"><div id="ck_roleauthorizedbyidp"></div>{term}</span></b></dt><dd>'
            f'<p>Works with Boolean operators.</p><p>Use this key to verify that the IdP authorized the role. '
            f'AWS STS supports two formats\n for the claim value:</p><p><b>JSON array (recommended):</b></p>'
            f'{pre(array)}<p><b>{delimited_label}</b></p>{pre(delimited)}'
            f'<p><b>Availability</b> – This key is present in requests. {authorized} {unclaimed}</p>'
            f'<p>{refused}</p>{pre("<span>{</span> \"Version\": \"2012-10-17\" }")}</dd></dl>')


def parameter(name: str, paragraphs: list[str]) -> str:
    body = "".join(f"<p>{paragraph}</p>" for paragraph in paragraphs)
    return (f'<dt><span class="term">\n <b>{name}</b>\n</span></dt>\n<dd>\n<p>The parameter.</p>{body}'
            f'<p>Required: No</p></dd>')


def page(name: list[str] = NAME, duration: list[str] = DURATION, role: list[str] = ROLE) -> str:
    return (f"<dl>{parameter('DurationSeconds', duration)}{parameter('RoleArn', role)}"
            f"{parameter('RoleSessionName', name)}</dl>")


def test_the_claims_naming_and_limiting_a_session_are_copied_as_the_page_gives_them():
    built = f.build(page(), guide())
    assert {key: value for key, value in built["sessionName"].items() if key != "sentences"} == {
        "member": "RoleSessionName", "claim": "https://aws.amazon.com/role_session_name",
        "refused": "ValidationError", "invalid": "InvalidIdentityToken"}
    assert {key: value for key, value in built["sessionDuration"].items() if key != "sentences"} == {
        "member": "DurationSeconds", "claim": "https://aws.amazon.com/session_duration", "least": 900, "most": 43200,
        "invalid": "InvalidIdentityToken"}
    assert built["sessionName"]["sentences"][3] == (
        "AWS STS returns ValidationError when the request omits the RoleSessionName parameter and the token carries "
        "no role_session_name claim, or when the two disagree.")
    assert len(built["sessionName"]["sentences"]) == 6 and len(built["sessionDuration"]["sentences"]) == 4


@pytest.mark.parametrize("name, duration, problem", [
    ([NAME[0].replace("its value names", "its value may name"), NAME[1]], DURATION,
     "that the claim names the session over the parameter"),
    ([NAME[0], NAME[1].replace("RoleSessionName</code> parameter.", "SessionName</code> parameter.")], DURATION,
     "names the parameter naming the session otherwise"),
    ([NAME[0].replace("no <code class=\"code\">role_session_name", "no <code class=\"code\">session_name"), NAME[1]],
     DURATION, "names the claim naming the session otherwise"),
    ([NAME[0]], DURATION, "what the claim naming the session must meet"),
    ([NAME[0], NAME[1], NAME[1]], DURATION, "what the claim naming the session must meet"),
    (NAME, [DURATION[0].replace("the lower of", "the higher of"), DURATION[1]], "the lower of the claim"),
    (NAME, [DURATION[0], DURATION[1].replace("43200 seconds", "600 seconds")], "no range"),
    (NAME, [DURATION[0], DURATION[1].replace("or is not a whole number", "")], "what STS answers a claim outside"),
    (NAME, [DURATION[0].replace("so the <code class=\"code\">session_duration", "so the <code class=\"code\">duration"),
            DURATION[1]], "names the claim limiting the session otherwise"),
])
def test_a_reworded_page_is_refused(name, duration, problem):
    with pytest.raises(ValueError, match=problem):
        f.build(page(name, duration), guide())


def test_the_roles_claim_is_copied_as_the_reference_and_the_guide_give_it():
    built = f.build(page(), guide())["sessionRole"]
    assert {key: value for key, value in built.items() if key not in ("sentences", "guideSentences")} == {
        "member": "RoleArn", "claim": "https://aws.amazon.com/roles", "invalid": "InvalidIdentityToken",
        "key": "sts:RoleAuthorizedByIdp", "authorized": "true", "unclaimed": "false", "delimiter": ";"}
    assert built["sentences"][2] == "Otherwise, AWS STS returns InvalidIdentityToken."
    assert built["guideSentences"][:3] == ["AWS STS supports two formats for the claim value:",
                                           "JSON array (recommended):", "Semicolon-delimited string:"]


@pytest.mark.parametrize("role, arguments, problem", [
    ([ROLE[0].replace("must include", "should include")], {}, "that the claim's list must include the role"),
    ([ROLE[0].replace("RoleAuthorizedByIdp</code>", "RoleAuthorizedByIdP</code>")], {}, "describes sts:RoleAuthorizedByIdp"),
    (ROLE, {"term": "sts:RoleAuthorizedByIdP"}, "describes sts:RoleAuthorizedByIdP"),
    (ROLE, {"refused": REFUSED.replace("InvalidIdentityToken", "ValidationError")}, "the code a role the claim"),
    (ROLE, {"authorized": AUTHORIZED.replace(">true<", ">false<")}, "the key's value when the claim lists the role"),
    (ROLE, {"unclaimed": UNCLAIMED.replace(">false<", ">true<")}, "one value with the claim and without it"),
    (ROLE, {"authorized": AUTHORIZED.replace("roles</code>", "role_arns</code>")}, "names the roles claim otherwise"),
    (ROLE, {"delimited": DELIMITED.replace(";", "; ")}, "no single delimiter"),
    (ROLE, {"delimited": DELIMITED.replace("RoleB", "RoleC")}, "other claims or other ARNs"),
    (ROLE, {"delimited": DELIMITED.replace(";", "a")}, "no single delimiter"),
    (ROLE, {"delimited_label": "Delimited string:"}, "as a JSON array and a delimited string"),
    (ROLE, {"array": ARRAY.replace("[", "").replace("]", "")}, "as a JSON array and a delimited string"),
])
def test_a_reworded_roles_claim_is_refused(role, arguments, problem):
    with pytest.raises(ValueError, match=problem):
        f.build(page(role=role), guide(**arguments))


def test_a_page_describing_a_parameter_or_key_other_than_once_is_refused():
    with pytest.raises(ValueError, match="describes the RoleSessionName parameter 0 times"):
        f.build(f"<dl>{parameter('DurationSeconds', DURATION)}</dl>", guide())
    with pytest.raises(ValueError, match="describes the DurationSeconds parameter 2 times"):
        f.build(page() + parameter("DurationSeconds", DURATION), guide())
    with pytest.raises(ValueError, match="describes the key ck_roleauthorizedbyidp 0 times"):
        f.build(page(), "<dl></dl>")


def test_stale_compares_everything_but_the_date():
    built = f.build(page(), guide())
    assert not f.stale(dict(built, _source={"retrieved": "2000-01-01"}), page(), guide())
    assert f.stale(built, page(duration=[DURATION[0], DURATION[1].replace("43200 seconds", "3600 seconds")]), guide())
    assert f.stale(built, page(), guide(delimited=DELIMITED.replace(";", "|")))


def test_verify_tells_a_stale_file_from_a_current_one(capsys):
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    pages = {f.PAGE: page(), f.GUIDE: guide()}
    assert f.stale(vendored, pages[f.PAGE], pages[f.GUIDE]) is False
    assert f.main(["--verify"], fetch=pages.__getitem__) == 0
    reworded = dict(pages, **{f.PAGE: page(duration=[DURATION[0], DURATION[1].replace("43200 seconds",
                                                                                          "3600 seconds")])})
    assert f.main(["--verify"], fetch=reworded.__getitem__) == 1
    assert "no longer says what the AWS STS API reference and the IAM User Guide do" in capsys.readouterr().err

    def unreachable(url):
        raise OSError("offline")
    assert f.main(["--verify"], fetch=unreachable) == 2


def test_the_vendored_file_is_what_its_fetcher_writes():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert (vendored["sessionName"]["claim"], vendored["sessionName"]["member"]) == (
        "https://aws.amazon.com/role_session_name", "RoleSessionName")
    assert (vendored["sessionDuration"]["least"], vendored["sessionDuration"]["most"]) == (900, 43200)
    assert (vendored["sessionRole"]["key"], vendored["sessionRole"]["delimiter"]) == ("sts:RoleAuthorizedByIdp", ";")
    assert vendored["_source"]["fetcher"] == "tools/aws/fetch_sts_web_identity_session_claims.py"
