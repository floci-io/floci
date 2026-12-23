#!/usr/bin/env python3
"""Tests for fetch_access_denied_forms.py, on checks laid out as AWS's evaluation suite lays out its checks of a refusal."""

from __future__ import annotations

import io
import json
import tarfile

import pytest

import fetch_access_denied_forms as f

COMMIT = "f" * 40

# SES's check of a send outside the caller's ses:FromAddress, as the suite writes it: the message an f-string bound to
# a name, compared through a list.
SES = '''
def run(ctx):
    """User 'x' is not authorized to perform 'ses:SendEmail', in a docstring, is no message."""
    ses = ctx.client("ses")
    iam = ctx.client("iam")
    expected_denied_msg = (
        f"User '{user_arn}' is not authorized to perform 'ses:SendEmail' on resource "
        f"'arn:aws:ses:{ctx.region}:{account}:identity/{denied}'"
    )
    denied_msgs = [e.get("Message") for e in denied_errs]
    assert denied_msgs == [expected_denied_msg] * 3
'''

# SESv2's check of a tracking override, the message compared in a tuple with the code.
SESV2 = '''
def run(ctx):
    sesv2 = ctx.client("sesv2")
    refused = _refusal(lambda: sesv2.send_bulk_email())
    expected = (
        "AccessDeniedException",
        f"User '{caller}' is not authorized to perform 'ses:ApplyTrackingConfigurationOverrides'",
    )
    assert refused == expected
'''

# A check masking the caller and the resource in the answer, and one whose message a function returns.
MASKED = '''
SERVICE = "secretsmanager"


def _expected(caller):
    return f"User: {caller} is not authorized to perform: secretsmanager:ListSecrets because no identity-based policy allows the secretsmanager:ListSecrets action"


def run(ctx):
    client = ctx.client(SERVICE)
    masked = message.replace(caller, "<caller>")
    assert masked == "User: <caller> is not authorized to perform: secretsmanager:GetSecretValue on resource: <secret> with an explicit deny in an identity-based policy"
    assert message == _expected(caller)
'''

# A check that only looks for a message in an answer, and one making clients of two APIs of the action's service.
UNCOMPARED = '''
def run(ctx):
    ses = ctx.client("ses")
    sesv2 = ctx.client("sesv2")
    assert f"User: {caller} is not authorized to perform: ses:SendEmail" in message
    assert message == f"User: {caller} is not authorized to perform: ses:ListIdentities on resource: *"
'''

# KMS's checks of a key: one message read, one worded as KMS words a key it does not find, and one naming no action.
KMS = '''
def run(ctx):
    kms = ctx.client("kms")
    sts = ctx.client("sts")
    assert message == f"User: {caller} is not authorized to perform: kms:Decrypt on resource: {key_arn} because no identity-based policy allows the kms:Decrypt action"
    assert other == (f"User: {caller} is not authorized to perform: kms:RetireGrant on this resource because the "
                     "resource does not exist in this Region")
    assert third == f"User: {caller} is not authorized to perform this operation"
'''

INDEX = [{"service": "ses", "url": "https://reference/ses.json"},
         {"service": "secretsmanager", "url": "https://reference/secretsmanager.json"},
         {"service": "kms", "url": "https://reference/kms.json"}]
REFERENCES = {
    "https://reference/ses.json": {
        "Operations": [{"Name": "SendEmail", "SDK": [{"Name": "ses", "Method": "send_email", "Package": "Boto3"},
                                                     {"Name": "sesv2", "Method": "send_email", "Package": "Boto3"}]}],
        "Actions": [{"Name": "SendEmail", "Resources": [{"Name": "identity"}]},
                    {"Name": "ApplyTrackingConfigurationOverrides"}, {"Name": "ListIdentities"}]},
    "https://reference/secretsmanager.json": {
        "Operations": [{"Name": "ListSecrets",
                        "SDK": [{"Name": "secretsmanager", "Method": "list_secrets", "Package": "Boto3"}]}],
        "Actions": [{"Name": "ListSecrets"}, {"Name": "GetSecretValue", "Resources": [{"Name": "Secret"}]}]},
    "https://reference/kms.json": {
        "Operations": [{"Name": "Decrypt", "SDK": [{"Name": "kms", "Method": "decrypt", "Package": "Boto3"}]}],
        "Actions": [{"Name": "Decrypt", "Resources": [{"Name": "key"}]},
                    {"Name": "RetireGrant", "Resources": [{"Name": "key"}]}]},
}


def archive(checks: dict[str, str], commit: str | None = COMMIT) -> bytes:
    """The suite's archive as GitHub serves it: one top directory, and the commit in the pax header."""
    buffer = io.BytesIO()
    headers = {"comment": commit} if commit else {}
    with tarfile.open(fileobj=buffer, mode="w:gz", format=tarfile.PAX_FORMAT, pax_headers=headers) as tar:
        for path, source in checks.items():
            data = source.encode("utf-8")
            member = tarfile.TarInfo(f"suite-{COMMIT[:7]}/{path}")
            member.size = len(data)
            tar.addfile(member, io.BytesIO(data))
    return buffer.getvalue()


def fetch(url: str) -> str:
    return json.dumps(INDEX if url == f.REFERENCE_INDEX else REFERENCES[url])


SUITE = {"behavioral/ses/check_from.py": SES, "behavioral/sesv2/check_override.py": SESV2,
         "behavioral/secretsmanager/check_masked.py": MASKED, "behavioral/ses/check_uncompared.py": UNCOMPARED,
         "behavioral/kms/check_key.py": KMS,
         "README.md": "User: x is not authorized to perform: ses:SendEmail"}


def built(suite: dict[str, str] = SUITE) -> list[dict]:
    payload = archive(suite)
    return f.build(f.read_all(fetch, lambda url: payload))["observations"]


def test_each_compared_message_is_recorded_for_the_api_answering_it():
    by_check = {(entry["check"], entry["action"]): entry for entry in built()}
    assert by_check[("behavioral/ses/check_from.py", "ses:SendEmail")] == {
        "check": "behavioral/ses/check_from.py", "api": "ses", "action": "ses:SendEmail", "resource": "arn",
        "actionHasResourceType": True,
        "form": "User '{caller}' is not authorized to perform '{action}' on resource '{resource}'"}
    assert by_check[("behavioral/sesv2/check_override.py", "ses:ApplyTrackingConfigurationOverrides")] == {
        "check": "behavioral/sesv2/check_override.py", "api": "sesv2",
        "action": "ses:ApplyTrackingConfigurationOverrides", "resource": None, "actionHasResourceType": False,
        "form": "User '{caller}' is not authorized to perform '{action}'"}


def test_a_masked_value_and_a_returned_message_are_read():
    by_action = {entry["action"]: entry for entry in built() if entry["check"].endswith("check_masked.py")}
    assert by_action["secretsmanager:GetSecretValue"]["form"] == (
        "User: {caller} is not authorized to perform: {action} on resource: {resource} {reason}")
    assert by_action["secretsmanager:GetSecretValue"]["api"] == "secretsmanager"
    assert by_action["secretsmanager:ListSecrets"]["form"] == "User: {caller} is not authorized to perform: {action} {reason}"
    assert by_action["secretsmanager:ListSecrets"]["resource"] is None


def test_a_message_looked_for_in_an_answer_is_not_recorded_and_two_apis_name_none():
    uncompared = [entry for entry in built() if entry["check"].endswith("check_uncompared.py")]
    assert [(entry["action"], entry["api"], entry["resource"]) for entry in uncompared] == [
        ("ses:ListIdentities", None, "*")]


@pytest.mark.parametrize("message, expected", [
    ("User: \x00 is not authorized to perform iam:GetAccessKeyLastUsed on resource: access key \x00",
     {"action": "iam:GetAccessKeyLastUsed", "resource": "named",
      "form": "User: {caller} is not authorized to perform {action} on resource: access key {}"}),
    ("User with accountId: \x00 is not authorized to perform: logs:PutSubscriptionFilter on resource: \x00",
     {"action": "logs:PutSubscriptionFilter", "resource": "arn",
      "form": "User with accountId: {caller} is not authorized to perform: {action} on resource: {resource}"}),
    ("User: \x00 is not authorized to perform: s3:GetObject on resource: \"arn:aws:s3:::\x00/\x00\" because no "
     "identity-based policy allows the s3:GetObject action",
     {"action": "s3:GetObject", "resource": "arn",
      "form": "User: {caller} is not authorized to perform: {action} on resource: \"{resource}\" {reason}"}),
    ("User: events.amazonaws.com is not authorized to perform: SNS:Publish on resource: \x00 because no "
     "resource-based policy allows the SNS:Publish action",
     {"action": "SNS:Publish", "resource": "arn",
      "form": "User: {caller} is not authorized to perform: {action} on resource: {resource} {reason}"}),
    ("User: \x00 is not authorized to perform: \x00 on resource: \x00 because no identity-based policy allows the "
     "\x00 action",
     {"action": None, "resource": "arn",
      "form": "User: {caller} is not authorized to perform: {action} on resource: {resource} {reason}"}),
])
def test_each_way_a_message_is_worded_is_read(message, expected):
    assert f.form(message) == expected


@pytest.mark.parametrize("message", [
    "User: \x00 is not authorized to perform this operation",
    "User: \x00 is not authorized to perform: kms:Decrypt on this resource because the resource does not exist",
    "User: \x00 is not authorized to perform: \x00\x00 because no identity-based policy allows the \x00 action",
    "User '\x00 is not authorized to perform 'ses:SendEmail'",
])
def test_a_message_worded_otherwise_is_not_read(message):
    assert f.form(message) is None


def test_a_message_worded_in_no_form_read_is_recorded_as_written_for_the_api_of_the_service_it_names():
    kms = [entry for entry in built() if entry["check"].endswith("check_key.py")]
    assert [(entry["api"], entry["action"], entry["form"]) for entry in kms if entry["form"] is not None] == [
        ("kms", "kms:Decrypt", "User: {caller} is not authorized to perform: {action} on resource: {resource} {reason}")]
    unread = sorted((entry for entry in kms if entry["form"] is None), key=lambda entry: entry["message"])
    assert unread == [
        {"check": "behavioral/kms/check_key.py", "api": None, "action": None, "resource": None,
         "actionHasResourceType": None, "form": None,
         "message": "User: {} is not authorized to perform this operation"},
        {"check": "behavioral/kms/check_key.py", "api": "kms", "action": None, "resource": None,
         "actionHasResourceType": None, "form": None,
         "message": "User: {} is not authorized to perform: kms:RetireGrant on this resource because the resource "
                    "does not exist in this Region"}]


@pytest.mark.parametrize("message, expected", [
    ("User: \x00 is not authorized to perform: kms:Decrypt on resource: \x00", "kms"),
    ("User: \x00 is not authorized to perform: kms:RetireGrant on this resource because the resource does not exist",
     "kms"),
    ("User: \x00 is not authorized to perform: neptune-graph:ReadDataViaQuery, neptune-graph:WriteDataViaQuery on "
     "resource: \x00", "neptune-graph"),
    ("User: \x00 is not authorized to perform: \x00 on resource: \x00", None),
    ("User: \x00 is not authorized to perform this operation", None),
    ("User with accountId: \x00 is not authorized to perform StopQuery on resources .", None),
])
def test_the_service_a_message_names_is_read_whether_or_not_its_form_is(message, expected):
    assert f.service(message) == expected


def test_an_archive_naming_no_commit_stops_the_build():
    payload = archive(SUITE, commit=None)
    with pytest.raises(ValueError, match="names no commit"):
        f.read_all(fetch, lambda url: payload)


def test_verify_compares_the_messages_and_not_the_commit(tmp_path, monkeypatch):
    output = tmp_path / "access-denied-forms.json"
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    payload = archive(SUITE)
    assert f.main([], fetch=fetch, fetch_archive=lambda url: payload) == 0
    assert f.main(["--verify"], fetch=fetch, fetch_archive=lambda url: archive(SUITE, commit="e" * 40)) == 0
    changed = dict(SUITE, **{"behavioral/sesv2/check_override.py": SESV2.replace("'{caller}'", "{caller}")})
    assert f.main(["--verify"], fetch=fetch, fetch_archive=lambda url: archive(changed)) == 1


def test_the_vendored_file_holds_what_ses_answers():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert re_commit(vendored["_source"]["commit"])
    forms = {(entry["api"], entry["action"]): entry["form"] for entry in vendored["observations"]}
    assert forms[("ses", "ses:SendEmail")] == (
        "User '{caller}' is not authorized to perform '{action}' on resource '{resource}'")
    assert forms[("sesv2", "ses:ApplyTrackingConfigurationOverrides")] == (
        "User '{caller}' is not authorized to perform '{action}'")


def re_commit(commit: str) -> bool:
    return len(commit) == 40 and all(c in "0123456789abcdef" for c in commit)
