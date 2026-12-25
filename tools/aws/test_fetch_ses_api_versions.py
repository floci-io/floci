#!/usr/bin/env python3
"""Tests for fetch_ses_api_versions.py, on pages in the markup of SES's developer guide, on an issue in the shape
GitHub's API serves one, and on a capture and probe in the shape of the published second measurement."""
from __future__ import annotations

import io
import json

import pytest

import fetch_ses_api_versions as f

KEY = ('<h3 id="iam-and-ses-restrict-api-version">Restricting by SES API version</h3>\n<p>By using the '
       '<code class="code">ses:ApiVersion</code> key in conditions, you can restrict\n access to SES based on the '
       'version of the SES API.</p>')
SMTP = ('<div class="awsdocs-note"><div class="awsdocs-note-text"><p>The SES SMTP interface uses SES API version 2 of\n'
        ' <code class="code">ses:SendRawEmail</code>.</p></div></div>')
BOUNCE = ('<p>The <code class="code">SendBounce</code> operation is available only in version 1 of the\n Amazon SES '
          'API (the <code class="code">aws ses</code> CLI commands and the SES v1 SDK clients).\n The Amazon SES '
          'API v2 has no equivalent operation.</p>')
STATEMENT = {"Effect": "Allow", "Action": ["ses:*"], "Resource": "*",
             "Condition": {"StringEquals": {"ses:ApiVersion": "2"}}}
CONFIGURATION_SETS = ('<p>You can use the SES console, the <code class="code">CreateConfigurationSet</code> action in '
                      'the\n Amazon SES API v2, or the <code class="code">aws sesv2 create-configuration-set</code> '
                      'command in the Amazon SES CLI v2\n to create a new configuration set.</p>')
CODE = '''import boto3, json

def client(svc, key, secret="test"):
    return boto3.client(svc, aws_access_key_id=key, aws_secret_access_key=secret)

def allow(condition=None):
    s = {"Effect": "Allow", "Action": "ses:SendEmail", "Resource": "*"}
    if condition:
        s["Condition"] = condition
    return s

policies = {
    "no condition": [allow()],
    "FeedbackAddress": [allow({"StringEquals": {"ses:FeedbackAddress": f"bounce@{domain}"}})],
    "ApiVersion": [allow({"StringEquals": {"ses:ApiVersion": "2"}})],
}

def send(policy, label, sender=good, to=(SIMULATOR,), v1=False, **more):
    key, secret = users[policy]
    try:
        if v1:
            client("ses", key, secret).send_email(Source=sender, Destination={"ToAddresses": list(to)}, Message=M)
        else:
            client("sesv2", key, secret).send_email(FromEmailAddress=sender, Destination={"ToAddresses": list(to)},
                                                   Content={"Simple": M}, **more)
        r = "OK"
    except Exception as e:
        r = e.response["Error"]["Code"]
    print(f"{policy:24} {label:44} -> {r}")

send("no condition", "From noreply@")
send("ApiVersion", "SES v2 SendEmail")
send("ApiVersion", "SES v1 SendEmail", v1=True)
'''
ANSWERS = ("no condition             From noreply@                               : 400 MessageRejected: Email address "
           "is not verified.\n"
           "ApiVersion               SES v2 SendEmail                            : 400 MessageRejected: Email address "
           "is not verified. The following identities failed the check in region EU-NORTH-1: noreply@example.com\n"
           "ApiVersion               SES v1 SendEmail                            : 403 AccessDenied: User "
           "'arn:aws:iam::111122223333:user/sender6' is not authorized to perform 'ses:SendEmail' on resource "
           "'arn:aws:ses:eu-north-1:111122223333:identity/noreply@example.com'\n")
EXPECTED = ("As on AWS. The capture account is in the SES sandbox and its sending identity is not verified, so a call "
            "that passes authorization answers `MessageRejected` (\"Email address is not verified\"); a call the "
            "policy refuses answers `AccessDeniedException`.\n\n"
            "Captured on AWS on 10 Dec 2026 (eu-north-1), the same calls by IAM users of one account:\n\n")


PROBE = '''import os


def main():
    if any(key.startswith('AWS_ENDPOINT_URL') for key in os.environ):
        raise SystemExit('Native capture refuses endpoint overrides')
'''
ROLE = "arn:aws:sts::000000000000:assumed-role/probe-role"
FROM = "probe@example.invalid"
REJECTED = {"Code": "MessageRejected", "Message": "Email address is not verified."}
# Each session's condition, and whether its SendEmail through ses and through sesv2 passes.
SESSIONS = {"unconditional": (None, True, True),
            "2010-12-01": ({"StringEquals": {"ses:ApiVersion": "2010-12-01"}}, False, False),
            "1": ({"StringEquals": {"ses:ApiVersion": "1"}}, True, False),
            "2": ({"StringEquals": {"ses:ApiVersion": "2"}}, False, True),
            "version-absent": ({"Null": {"ses:ApiVersion": "true"}}, False, False)}


def session_calls(mode: str, condition: dict | None, v1: bool, v2: bool) -> list[dict]:
    statement = {"Effect": "Allow", "Action": "ses:SendEmail", "Resource": "*"}
    if condition is not None:
        statement["Condition"] = condition
    session = f"classic-{mode}"
    refusal = {"Message": f"User '{ROLE}/{session}' is not authorized to perform 'ses:SendEmail' on resource "
                          f"'arn:aws:ses:us-east-1:000000000000:identity/{FROM}'"}
    made = [{"label": f"assume-{mode}-0", "service": "sts", "operation": "assume-role", "code": "Success",
             "parameters": {"RoleSessionName": session,
                            "Policy": json.dumps({"Version": "2012-10-17", "Statement": [statement]})}}]
    for label, service, passes, member, refused in (("simple", "ses", v1, "Source", "AccessDenied"),
                                                    ("v2-simple", "sesv2", v2, "FromEmailAddress",
                                                     "AccessDeniedException")):
        made.append({"label": f"iam-{mode}-{label}", "service": service, "operation": "send-email",
                     "parameters": {member: FROM}, "code": "MessageRejected" if passes else refused,
                     "error": REJECTED if passes else {**refusal, "Code": refused}})
    return made


def measured(sessions: dict | None = None, extra: list[dict] | None = None) -> str:
    made = [call for mode, given in (sessions or SESSIONS).items() for call in session_calls(mode, *given)]
    return json.dumps({"captured_at": "2026-09-28T13:36:32+00:00", "region": "us-east-1",
                       "calls": made + (extra or [])})


def page(content: str) -> str:
    return f'<html><div id="main-col-body">{content}<div id="js_error_message"></div></html>'


def example(version: str = "2", value: str = "2", statement: dict | None = None) -> str:
    shown = json.dumps(statement or {**STATEMENT, "Condition": {"StringEquals": {"ses:ApiVersion": value}}})
    return (f'<h3 id="iam-and-ses-examples-access-specific-ses-api-version">Allowing Access to only SES API version '
            f'{version}</h3>\n<p>The following policy allows a user to call only the SES actions of API\n version '
            f'{version}.</p><awsdocs-tabs><pre class="programlisting"><div class="code-btn-container"><div '
            f'class="btn-copy-code" title="Copy"></div></div><!--DEBUG: cli (json)--><code class="json "><code>'
            f'<span>{{</span>"Version":"2012-10-17","Statement":[{shown}]}}</code></code></pre></awsdocs-tabs>'
            f'<h3 id="next">Allowing Access to Email-Sending Actions Only</h3><p>Another policy.</p>')


def access(examples: str | None = None, bounce: str = BOUNCE, key: str = KEY) -> str:
    return page(key + SMTP + (example() if examples is None else examples) + bounce)


def issue(code: str = CODE, answers: str = ANSWERS, expected: str = EXPECTED) -> str:
    return json.dumps({"body": f"### Reproduction steps\n\n```python\n{code}```\n\n### Expected behavior\n\n"
                               f"{expected}```\n{answers}```\n"})


def pages(**replaced) -> dict[str, str]:
    found = {f.ACCESS: access(), f.CONFIGURATION_SETS: page(CONFIGURATION_SETS), f.CAPTURE: issue(),
             f.MEASURED: measured(), f.PROBE: PROBE}
    found.update(replaced)
    return found


def build(read: dict[str, str]) -> dict:
    return f.build(read.__getitem__)


def test_the_version_the_guide_gives_a_value_takes_it_on_the_client_it_names_it_by():
    built = build(pages())
    assert built["keys"] == [{"key": "ses:ApiVersion", "apiValue": "1", "client": "ses", "version": "1"},
                             {"key": "ses:ApiVersion", "apiValue": "2", "client": "sesv2", "version": "2"}]
    assert built["key"]["sentence"] == ("By using the ses:ApiVersion key in conditions, you can restrict access to SES "
                                        "based on the version of the SES API.")
    assert [(each["version"], each["client"], each["page"]) for each in built["versions"]] == [
        ("1", "ses", f.ACCESS), ("2", "sesv2", f.CONFIGURATION_SETS)]
    assert built["examples"][0]["statement"] == STATEMENT
    assert built["smtp"] == {"sentence": "The SES SMTP interface uses SES API version 2 of ses:SendRawEmail.",
                             "version": "2", "action": "ses:SendRawEmail"}


def test_the_measured_calls_are_read_from_the_published_code_with_aws_answer_to_each():
    measured = build(pages())["capture"]
    assert (measured["date"], measured["region"]) == ("10 Dec 2026", "eu-north-1")
    assert measured["condition"] == {"StringEquals": {"ses:ApiVersion": "2"}}
    assert measured["calls"] == [
        {"label": "SES v2 SendEmail", "client": "sesv2", "method": "send_email", "passes": True,
         "answer": "400 MessageRejected"},
        {"label": "SES v1 SendEmail", "client": "ses", "method": "send_email", "passes": False,
         "refusedAction": "ses:SendEmail", "answer": "403 AccessDenied"}]


def test_a_version_the_guide_gives_no_value_takes_the_one_its_client_alone_passes_under_in_the_second_measurement():
    built = build(pages())
    assert [(each["version"], each["apiValue"]) for each in built["keys"]] == [("1", "1"), ("2", "2")]
    second = built["measured"]
    assert (second["captured"], second["region"], second["probe"]) == ("2026-09-28T13:36:32+00:00", "us-east-1",
                                                                       f.PROBE_PAGE)
    assert [(each["session"], [call["passes"] for call in each["calls"]]) for each in second["sessions"]] == [
        ("classic-unconditional", [True, True]), ("classic-2010-12-01", [False, False]), ("classic-1", [True, False]),
        ("classic-2", [False, True]), ("classic-version-absent", [False, False])]


def test_a_version_no_session_passes_its_client_alone_under_takes_none():
    sessions = {mode: given for mode, given in SESSIONS.items() if mode != "1"}
    assert [each["version"] for each in build(pages(**{f.MEASURED: measured(sessions)}))["keys"]] == ["2"]


def test_a_probe_retry_is_not_read_as_a_measurement():
    retry = session_calls("1", SESSIONS["1"][0], False, False)[1]
    retry = {**retry, "label": "iam-1-readiness-0"}
    assert build(pages(**{f.MEASURED: measured(extra=[retry])}))["keys"][0]["apiValue"] == "1"


def test_a_client_passing_where_the_key_is_absent_is_refused():
    absent = {**SESSIONS, "version-absent": (SESSIONS["version-absent"][0], True, False)}
    with pytest.raises(ValueError, match="passes the \\['ses'\\] client where ses:ApiVersion is absent"):
        build(pages(**{f.MEASURED: measured(absent)}))


def test_a_client_passing_alone_under_two_values_is_refused():
    both = {**SESSIONS, "2010-12-01": (SESSIONS["2010-12-01"][0], True, False)}
    with pytest.raises(ValueError, match="passes the aws ses client alone under \\['1', '2010-12-01'\\], not one"):
        build(pages(**{f.MEASURED: measured(both)}))


def test_a_second_measurement_disagreeing_with_the_guide_is_refused():
    swapped = {**SESSIONS, "2": (SESSIONS["2"][0], False, False), "2010-12-01": (SESSIONS["2010-12-01"][0], False, True)}
    with pytest.raises(ValueError, match="passes the aws sesv2 client alone under \\['2010-12-01'\\], not the 2"):
        build(pages(**{f.MEASURED: measured(swapped)}))


def test_a_second_measurement_refusing_both_clients_under_the_guide_s_value_is_refused():
    refused = {**SESSIONS, "2": (SESSIONS["2"][0], False, False)}
    with pytest.raises(ValueError, match="passes the aws sesv2 client alone under \\[\\], not the 2"):
        build(pages(**{f.MEASURED: measured(refused)}))


def test_a_session_refused_on_another_action_is_refused():
    calls = json.loads(measured())
    for call in calls["calls"]:
        if call["label"] == "iam-2-simple":
            call["error"]["Message"] = call["error"]["Message"].replace("'ses:SendEmail'", "'ses:SendRawEmail'")
    with pytest.raises(ValueError, match="refuses iam-2-simple otherwise than its session ses:SendEmail"):
        build(pages(**{f.MEASURED: json.dumps(calls)}))


def test_a_session_answered_neither_as_under_no_condition_nor_refused_is_refused():
    calls = json.loads(measured())
    for call in calls["calls"]:
        if call["label"] == "iam-1-simple":
            call["code"] = "Throttling"
    with pytest.raises(ValueError, match="neither as under no condition nor refused"):
        build(pages(**{f.MEASURED: json.dumps(calls)}))


def test_no_session_under_no_condition_is_refused():
    sessions = {mode: given for mode, given in SESSIONS.items() if mode != "unconditional"}
    with pytest.raises(ValueError, match="no one session under no condition"):
        build(pages(**{f.MEASURED: measured(sessions)}))


def test_a_probe_that_runs_against_any_endpoint_is_refused():
    with pytest.raises(ValueError, match="does not refuse an endpoint other than AWS's"):
        build(pages(**{f.PROBE: PROBE.replace("raise SystemExit", "print")}))


def test_a_measurement_disagreeing_with_the_guide_is_refused():
    v2 = ANSWERS.splitlines()[1]
    refused = v2[:v2.index(": 400")] + (": 403 AccessDeniedException: User 'arn:aws:iam::111122223333:user/sender5' is "
                                        "not authorized to perform 'ses:SendEmail' on resource 'x'")
    swapped = ANSWERS.replace(v2, refused)
    with pytest.raises(ValueError, match="measures ses:ApiVersion 2 otherwise"):
        build(pages(**{f.CAPTURE: issue(answers=swapped)}))


def test_a_measured_call_through_the_other_version_passing_is_refused():
    passed = ANSWERS.replace("403 AccessDenied: User 'arn:aws:iam::111122223333:user/sender6' is not authorized to "
                             "perform 'ses:SendEmail' on resource 'arn:aws:ses:eu-north-1:111122223333:identity/"
                             "noreply@example.com'", "400 MessageRejected: Email address is not verified.")
    with pytest.raises(ValueError, match="otherwise than"):
        build(pages(**{f.CAPTURE: issue(answers=passed)}))


def test_an_answer_neither_passing_nor_refused_is_refused():
    with pytest.raises(ValueError, match="neither passing nor refused"):
        build(pages(**{f.CAPTURE: issue(answers=ANSWERS.replace("403 AccessDenied", "500 InternalFailure"))}))


def test_a_call_aws_gave_no_answer_to_is_refused():
    with pytest.raises(ValueError, match="answer to no call 'SES v1 SendEmail'"):
        build(pages(**{f.CAPTURE: issue(answers=ANSWERS.replace("SES v1 SendEmail", "SES v1 Other"))}))


def test_an_example_whose_value_is_not_its_version_is_refused():
    with pytest.raises(ValueError, match="gives version 2 the value v2"):
        build(pages(**{f.ACCESS: access(example(value="v2"))}))


def test_an_example_allowing_other_than_every_action_is_refused():
    with pytest.raises(ValueError, match="not one allowing ses:\\*"):
        build(pages(**{f.ACCESS: access(example(statement={**STATEMENT, "Action": ["ses:SendEmail"]}))}))


def test_an_example_of_a_version_no_page_names_the_client_of_is_refused():
    with pytest.raises(ValueError, match="no page names its client"):
        build(pages(**{f.ACCESS: access(example(version="3", value="3"))}))


def test_a_version_named_by_two_clients_is_refused():
    other = CONFIGURATION_SETS.replace("Amazon SES API v2", "Amazon SES API v1").replace("CLI v2", "CLI v1")
    with pytest.raises(ValueError, match="names version 1 by aws sesv2"):
        build(pages(**{f.CONFIGURATION_SETS: page(other)}))


def test_a_reworded_key_sentence_is_refused():
    with pytest.raises(ValueError, match="0 sentences saying what the key restricts"):
        build(pages(**{f.ACCESS: access(key=KEY.replace("restrict\n access", "limit\n access"))}))


def test_a_capture_without_its_code_or_answers_is_refused():
    with pytest.raises(ValueError, match="gives no code, capture on AWS"):
        build(pages(**{f.CAPTURE: issue(expected=EXPECTED.replace("Captured on AWS", "Captured locally"))}))


def test_published_code_with_no_call_under_the_policy_is_refused():
    with pytest.raises(ValueError, match="makes no call under its policy"):
        build(pages(**{f.CAPTURE: issue(code=CODE.replace('send("ApiVersion"', 'send("Other"'))}))


def test_a_page_without_its_main_column_is_refused():
    with pytest.raises(ValueError, match="no main column"):
        build(pages(**{f.ACCESS: "<html></html>"}))


def test_stale_compares_what_the_pages_give_now():
    read = pages()
    vendored = build(read)
    rest = (read[f.MEASURED], read[f.PROBE])
    assert not f.stale(vendored, read[f.ACCESS], read[f.CONFIGURATION_SETS], read[f.CAPTURE], *rest)
    changed = issue(answers=ANSWERS.replace("SES v1 SendEmail ", "SES v1 SendEmail"))
    assert not f.stale(vendored, read[f.ACCESS], read[f.CONFIGURATION_SETS], changed, *rest)
    reworded = page(CONFIGURATION_SETS.replace("to create a new", "to make a new"))
    assert f.stale(vendored, read[f.ACCESS], reworded, read[f.CAPTURE], *rest)
    remeasured = measured().replace("2026-09-28", "2026-09-29")
    assert f.stale(vendored, read[f.ACCESS], read[f.CONFIGURATION_SETS], read[f.CAPTURE], remeasured, read[f.PROBE])


def test_the_token_goes_with_the_measurement_and_with_no_page(monkeypatch):
    sent = {}

    def answer(request, timeout):
        sent[request.full_url] = request.get_header("Authorization")
        return io.BytesIO(b"text")

    monkeypatch.setenv("GITHUB_TOKEN", "t0ken")
    monkeypatch.setattr(f.fetch_smithy_required_actions._OPENER, "open", answer)
    assert [f.fetch_url(url) for url in f.PAGES] == ["text"] * 5
    assert sent == {f.ACCESS: None, f.CONFIGURATION_SETS: None, f.CAPTURE: "Bearer t0ken",
                    f.MEASURED: None, f.PROBE: None}
