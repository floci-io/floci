"""Tests for fetch_iam_incomplete_arns.py: what IAM does with an incomplete ARN in a policy's Resource."""

from __future__ import annotations

import io
import tarfile

import pytest

import fetch_iam_incomplete_arns as f

COMMIT = "0123456789abcdef0123456789abcdef01234567"
NOTE = ('<div class="awsdocs-note-text"><p>When you specify an incomplete ARN (one with fewer than the standard six\n'
        '  fields) in an identity-based policy, AWS automatically completes the ARN by adding wildcard\n'
        '  characters (*) to all missing fields. For example, specifying <code class="code">arn:aws:sqs</code> is '
        'equivalent to\n  <code class="code">arn:aws:sqs:*:*:*</code>, which grants access to all Amazon Amazon SQS '
        'resources\n  across all regions and accounts. However, session policies passed to AWS STS AssumeRole,\n'
        '  AssumeRoleWithWebIdentity, and AssumeRoleWithSAML requests, do not support incomplete ARNs.\n'
        '  Using an incomplete ARN in a session policy will result in a <code class="code">'
        'MalformedPolicyDocumentException</code> error.</p></div>')
OTHER_NOTE = '<div class="awsdocs-note-text"><p>Paths cannot be created in the console.</p></div>'
POLICIES = ('<p>Identity-based policies can be further categorized:</p><ul><li><p><span id="managedpolicy" '
            'xreflabel="managed policy"></span><b>Managed\n policies</b> &#8211; Standalone identity-based policies '
            'that you can attach to\n multiple users, groups, and roles in your AWS account. There are two types of '
            'managed\n policies:</p></li></ul>')
FEDERATION = '''
_SHORT_ARN = "arn:aws:sqs"
_FULL_ARN = "arn:aws:sqs:*:*:*"


def _refused(fn):
    try:
        fn()
    except ClientError as exc:
        return exc.response["Error"]["Code"], exc.response["Error"]["Message"]


def run(ctx):
    sts = ctx.client("sts")
    sts.get_federation_token(Name="fed", Policy=_policy(_FULL_ARN))
    got = _refused(lambda: sts.get_federation_token(Name="fed", Policy=_policy(_SHORT_ARN)))
    assert got == ("MalformedPolicyDocument", f"The following resources are invalid : {_SHORT_ARN}"), got
'''
WEB_IDENTITY = '''
_TRUNCATED = "arn:aws:ssm:*"


def run(ctx):
    cid = ctx.client("cognito-identity")
    sts = ctx.client("sts")

    def exchange(session, policy):
        token = cid.get_open_id_token_for_developer_identity(IdentityPoolId="p")["Token"]
        return sts.assume_role_with_web_identity(RoleArn="r", WebIdentityToken=token, Policy=policy)

    code, message = _refusal(lambda: exchange("truncated", _scope(_TRUNCATED)))
    assert (code, message) == (
        "MalformedPolicyDocument",
        "The following resources are invalid. They must be either '*' or an arn pattern: "
        f"{_TRUNCATED}",
    ), message
'''
# A refusal of a complete ARN, and one of another code: neither is about an incomplete ARN.
UNRELATED = '''
_ARN = "arn:aws:sqs:us-east-1:111122223333:queue"
_SHORT = "arn:aws:sqs"


def run(ctx):
    sts = ctx.client("sts")
    got = _refused(lambda: sts.assume_role(RoleArn="r", Policy=_policy(_ARN)))
    assert got == ("MalformedPolicyDocument", f"Policy names {_ARN}"), got
    other = _refused(lambda: sts.assume_role(RoleArn="r", Policy=_policy(_SHORT)))
    assert other == ("PackedPolicyTooLarge", f"Too large: {_SHORT}"), other
'''
MODEL = {
    "operations": {name: {} for name in ("AssumeRole", "AssumeRoleWithWebIdentity", "AssumeRoleWithSAML",
                                         "GetFederationToken")},
    "shapes": {
        "MalformedPolicyDocumentException": {"type": "structure", "exception": True,
                                             "error": {"code": "MalformedPolicyDocument", "httpStatusCode": 400}},
        "PackedPolicyTooLargeException": {"type": "structure", "exception": True,
                                          "error": {"code": "PackedPolicyTooLarge", "httpStatusCode": 400}},
    },
}


def archive(checks: dict[str, str]) -> bytes:
    buffer = io.BytesIO()
    with tarfile.open(fileobj=buffer, mode="w:gz", format=tarfile.PAX_FORMAT,
                      pax_headers={"comment": COMMIT}) as tar:
        for path, source in checks.items():
            data = source.encode()
            info = tarfile.TarInfo("suite-main/" + path)
            info.size = len(data)
            tar.addfile(info, io.BytesIO(data))
    return buffer.getvalue()


def pages(notes: dict[str, str] | None = None, checks: dict[str, str] | None = None) -> dict:
    read: dict[str, object] = {url: OTHER_NOTE + NOTE for url in f.NOTE_PAGES}
    read.update(notes or {})
    read[f.POLICIES_PAGE] = POLICIES
    read[f.ARCHIVE] = f.read_suite(archive(checks if checks is not None else {
        "behavioral/sts/check_federation.py": FEDERATION,
        "behavioral/sts/check_web_identity.py": WEB_IDENTITY,
        "behavioral/sts/check_unrelated.py": UNRELATED,
    }), "MalformedPolicyDocument")
    return read


def build(read: dict) -> dict:
    return f.build(read.__getitem__, MODEL, "botocore test")


def test_the_note_gives_what_an_incomplete_arn_is_completed_with_and_who_refuses_one():
    built = build(pages())
    assert built["completed"]["policy"] == "identity-based policy"
    assert built["completed"]["fill"] == "*"
    assert built["completed"]["fields"] == 6
    assert built["completed"]["example"] == {"incomplete": "arn:aws:sqs", "complete": "arn:aws:sqs:*:*:*"}
    assert built["refused"] == {"operations": ["AssumeRole", "AssumeRoleWithWebIdentity", "AssumeRoleWithSAML"],
                                "shape": "MalformedPolicyDocumentException", "code": "MalformedPolicyDocument",
                                "status": 400}


def test_a_managed_policy_is_read_as_identity_based():
    assert build(pages())["managedPolicies"] == {
        "sentence": "Managed policies \u2013 Standalone identity-based policies that you can attach to multiple users, "
                    "groups, and roles in your AWS account.",
        "identityBased": True}


def test_each_check_asserting_the_refusal_of_an_incomplete_arn_gives_its_operations_message():
    messages = build(pages())["messages"]
    assert {operation: entry["message"] for operation, entry in messages.items()} == {
        "AssumeRoleWithWebIdentity": "The following resources are invalid. They must be either '*' or an arn "
                                     "pattern: {resource}",
        "GetFederationToken": "The following resources are invalid : {resource}",
    }
    assert messages["GetFederationToken"]["checks"] == [
        f"{f.SUITE}/blob/{COMMIT}/behavioral/sts/check_federation.py"]


def test_an_example_not_completed_with_the_fill_is_refused():
    wrong = NOTE.replace("arn:aws:sqs:*:*:*</code>", "arn:aws:sqs:us-east-1:*:*</code>")
    with pytest.raises(ValueError, match="not \\* in each"):
        build(pages({url: wrong for url in f.NOTE_PAGES}))


def test_a_page_whose_note_reads_otherwise_is_refused():
    reworded = NOTE.replace("do not support incomplete ARNs", "may refuse incomplete ARNs")
    with pytest.raises(ValueError, match="does not read"):
        build(pages({f.NOTE_PAGES[2]: reworded}))


def test_a_page_without_the_note_is_refused():
    with pytest.raises(ValueError, match="holds 0 notes"):
        build(pages({f.NOTE_PAGES[0]: OTHER_NOTE}))


def test_pages_disagreeing_are_refused():
    other = NOTE.replace("AssumeRoleWithWebIdentity, and AssumeRoleWithSAML", "and AssumeRoleWithSAML")
    with pytest.raises(ValueError, match="say different things"):
        build(pages({f.NOTE_PAGES[1]: other}))


def test_an_operation_the_model_lacks_is_refused():
    model = {**MODEL, "operations": {"AssumeRole": {}}}
    with pytest.raises(ValueError, match="has no"):
        f.build(pages().__getitem__, model, "botocore test")


def test_two_messages_asserted_of_one_operation_are_refused():
    again = FEDERATION.replace("are invalid :", "are not valid :")
    with pytest.raises(ValueError, match="two messages"):
        build(pages(checks={"behavioral/sts/a.py": FEDERATION, "behavioral/sts/b.py": again}))
