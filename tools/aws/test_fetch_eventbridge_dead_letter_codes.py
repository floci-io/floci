#!/usr/bin/env python3
"""Tests for fetch_eventbridge_dead_letter_codes.py, on the guide's markup and checks written as the suite's are."""
from __future__ import annotations

import io
import json
import tarfile

import pytest

import fetch_eventbridge_dead_letter_codes as f

COMMIT = "f50b34c641b6bf6672ece25e44e6ac269475d276"


def item(name: str, nested: str = "") -> str:
    return f'<li class="listitem"><p><code class="code">{name}</code></p>{nested}</li>'


def page(*codes: str) -> str:
    listed = "".join(f'<li class="listitem">\n<p><code class="code">{code}</code></p>\n</li>' for code in codes)
    nested = (f'<p>The following is a sample of the error codes a DLQ can return:</p><div class="itemizedlist">'
              f'<ul class="itemizedlist">{listed}</ul></div>')
    conditions = ('<div class="itemizedlist"><ul class="itemizedlist">'
                  '<li class="listitem"><p><code class="code">MaximumRetryAttempts</code></p></li></ul></div>')
    return (f'<div id="main-col-body"><p>Each message in your DLQ will include the following custom attributes:</p>'
            f'<div class="itemizedlist"><ul class="itemizedlist">{item("RULE_ARN")}{item("ERROR_CODE", nested)}'
            f'{item("EXHAUSTED_RETRY_CONDITION", conditions)}</ul></div></div>')


# A check as the suite writes one: a role-making helper given the trusted service, twin targets, and the code the
# untrusting one is dead-lettered with passed into the function comparing it.
UNTRUSTED = '''
import json

_DETAIL = "Sim2real"


def _trust(service):
    return json.dumps({"Version": "2012-10-17", "Statement": [
        {"Effect": "Allow", "Principal": {"Service": service}, "Action": "sts:AssumeRole"}]})


def _create_role(ctx, name, trusted_service):
    iam = ctx.client("iam")
    return iam.create_role(RoleName=name, AssumeRolePolicyDocument=_trust(trusted_service))["Role"]["Arn"]


def _attr(msg, key):
    return msg["MessageAttributes"][key]["StringValue"]


def _make_rule(ctx, name, target):
    ctx.client("events").put_targets(Rule=name, Targets=[target])


def _rounds(dead, bad, *, expected_bad_code):
    code = _attr(dead[bad], "ERROR_CODE")
    if code == expected_bad_code:
        return
    assert code == "NOT_A_CODE"


def run(ctx):
    good_role = _create_role(ctx, "good", "events.amazonaws.com")
    bad_role = _create_role(ctx, "bad", "lambda.amazonaws.com")
    target = {"Id": "t", "Arn": "arn"}
    _make_rule(ctx, "good", {**target, "RoleArn": good_role})
    _make_rule(ctx, "bad", {**target, "RoleArn": bad_role})
    _rounds({}, "bad", expected_bad_code="FAILED_TO_ASSUME_ROLE")
'''

# A check whose one role's trust policy is a module constant, compared through a subscript on the message.
CONSTANT = '''
import json

_TRUST = {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Principal": {"Service": "events.amazonaws.com"},
                                                  "Action": "sts:AssumeRole"}]}


def _make_role(ctx, iam):
    return iam.create_role(RoleName="r", AssumeRolePolicyDocument=json.dumps(_TRUST))["Role"]["Arn"]


def run(ctx):
    role = _make_role(ctx, ctx.client("iam"))
    ctx.client("events").put_targets(Rule="r", Targets=[{"Id": "t", "Arn": "arn", "RoleArn": role}])
    message = {}
    assert message["MessageAttributes"]["ERROR_CODE"]["StringValue"] == "NO_PERMISSIONS"
'''

# A check whose role's trust policy comes from somewhere the reading does not follow.
UNREAD = '''
def run(ctx):
    role = ctx.client("iam").create_role(RoleName="r", AssumeRolePolicyDocument=ctx.policy())["Role"]["Arn"]
    ctx.client("events").put_targets(Rule="r", Targets=[{"Id": "t", "RoleArn": role}])
    assert ctx.code("ERROR_CODE") == "TIMEOUT"
'''


def archive(checks: dict[str, str], commit: str | None = COMMIT) -> bytes:
    buffer = io.BytesIO()
    headers = {"comment": commit} if commit else {}
    with tarfile.open(fileobj=buffer, mode="w:gz", format=tarfile.PAX_FORMAT, pax_headers=headers) as tar:
        for path, source in checks.items():
            data = source.encode("utf-8")
            member = tarfile.TarInfo(f"suite-{COMMIT[:7]}/{path}")
            member.size = len(data)
            tar.addfile(member, io.BytesIO(data))
    return buffer.getvalue()


SUITE = {"behavioral/events/check_untrusted.py": UNTRUSTED, "behavioral/events/check_constant.py": CONSTANT,
         "behavioral/events/check_unread.py": UNREAD, "behavioral/s3/check_other.py": "def run(ctx):\n    pass\n"}
CODES = ("FAILED_TO_ASSUME_ROLE", "NO_PERMISSIONS", "TIMEOUT")


def built(codes: tuple[str, ...] = CODES, suite: dict[str, str] = SUITE) -> dict:
    return f.build(f.sources(lambda url: page(*codes), lambda url: archive(suite)).__getitem__)


def test_the_codes_are_the_ones_the_page_lists_under_the_error_code_attribute():
    assert f.codes(page(*CODES)) == list(CODES)
    with pytest.raises(ValueError, match="lists no error codes under ERROR_CODE"):
        f.codes(page().replace("ERROR_CODE", "ERROR_KIND"))
    with pytest.raises(ValueError, match="lists no error codes"):
        f.codes(page("MaximumRetryAttempts"))


def test_a_check_gives_the_codes_it_compares_the_error_code_with_and_the_trust_of_each_target_role():
    # Catches: a role read from the helper's own parameter rather than each call's, or a code from a parameter lost.
    assert f.Check(UNTRUSTED).observation() == {
        "compared": ["FAILED_TO_ASSUME_ROLE", "NOT_A_CODE"],
        "targetRoles": [["events.amazonaws.com"], ["lambda.amazonaws.com"]]}
    assert f.Check(CONSTANT).observation() == {"compared": ["NO_PERMISSIONS"],
                                               "targetRoles": [["events.amazonaws.com"]]}
    assert f.Check(UNREAD).observation() == {"compared": ["TIMEOUT"], "targetRoles": [None]}


def test_the_vendored_file_keeps_each_check_with_a_listed_code_or_a_target_role():
    document = built()
    assert document["codes"] == list(CODES)
    assert document["_source"]["commit"] == COMMIT
    assert document["observations"] == [
        {"check": "behavioral/events/check_constant.py", "codes": ["NO_PERMISSIONS"],
         "targetRoles": [["events.amazonaws.com"]]},
        {"check": "behavioral/events/check_unread.py", "codes": ["TIMEOUT"], "targetRoles": [None]},
        {"check": "behavioral/events/check_untrusted.py", "codes": ["FAILED_TO_ASSUME_ROLE"],
         "targetRoles": [["events.amazonaws.com"], ["lambda.amazonaws.com"]]}]


def test_a_suite_comparing_no_listed_code_is_refused():
    with pytest.raises(ValueError, match="no check of .* compares a dead-lettered message's ERROR_CODE"):
        built(codes=("INVALID_JSON",))


def test_stale_says_whether_the_sources_now_give_something_else():
    vendored = built()
    assert not f.stale(json.loads(json.dumps(vendored)), lambda url: page(*CODES), lambda url: archive(SUITE))
    assert f.stale(vendored, lambda url: page(*CODES, "UNKNOWN"), lambda url: archive(SUITE))
    assert f.stale(vendored, lambda url: page(*CODES), lambda url: archive({
        **SUITE, "behavioral/events/check_constant.py": CONSTANT.replace("NO_PERMISSIONS", "TIMEOUT")}))

