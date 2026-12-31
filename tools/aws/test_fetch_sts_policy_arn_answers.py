"""Tests for fetch_sts_policy_arn_answers.py: what STS answers the managed session policies a request names."""

from __future__ import annotations

import io
import json
import tarfile

import pytest

import fetch_sts_policy_arn_answers as f

COMMIT = "0123456789abcdef0123456789abcdef01234567"
NOT_A_POLICY = "At least one ARN in the request is not an IAM Managed Policy ARN."
NO_SUCH = "At least one Policy ARN in the PolicyArns parameter does not match an existing IAM Managed Policy ARN."
OVER_LIMIT = "The limit of ARNs for the PolicyArns parameter was exceeded. 10 ARNs can be requested at most in an API request."
# A policy ARN of 2048 characters once the account stands for its twelve digits, its name far past a policy's.
LONG = "arn:aws:iam::{{account}}:policy/" + "x" * (2048 - len("arn:aws:iam::000000000000:policy/"))


def refused(message: str, code: str = "ValidationError") -> dict:
    return {"status": 400, "body": {"ErrorResponse": {"Error": {"Code": code, "Message": message}}}}


def step(index: int, operation: str, arn: str | list[str] | None, output: dict, service: str = "sts") -> dict:
    body = {"Action": operation}
    for at, each in enumerate([arn] if isinstance(arn, str) else arn or [], 1):
        body[f"PolicyArns.member.{at}.arn"] = each
    return {"index": index, "phase": "act", "service": service, "operation": operation, "input": {"body": body},
            "output": output}


BINDINGS = [{"name": "account", "kind": "env"},
            {"name": "policy_name", "kind": "generated", "prefix": "probe-", "suffix_length": 8},
            {"name": "long_arn", "kind": "input", "pinned": LONG},
            {"name": "policy_arn", "kind": "minted", "origin": {"step": 1}}]

ASSUME_ROLE = {"id": "sts-assume-role-policy-arns", "bindings": BINDINGS, "steps": [
    step(1, "CreatePolicy", None, {"status": 200, "body": {}}, service="iam"),
    step(2, "AssumeRole", "{{policy_arn}}", {"status": 200, "body": {}}),
    step(3, "AssumeRole", "arn:aws:iam::{{account}}:policy/{{policy_name}}", {"status": 200, "body": {}}),
    step(4, "AssumeRole", "arn:aws:iam::aws:po", refused("1 validation error detected: Value 'arn:aws:iam::aws:po' at "
                                                         "'policyArns.1.member.arn' failed to satisfy constraint")),
    step(5, "AssumeRole", "arn:aws:iam::aws:pol", refused(NOT_A_POLICY)),
    step(6, "AssumeRole", "{{long_arn}}", refused("PolicyDescriptorType(arn=" + LONG + ") is not a valid ARN")),
    step(7, "AssumeRole", "arn:aws:iam::{{account}}:policy/{{policy_name}}" + chr(0x84), refused(NO_SUCH)),
]}
SAML = {"id": "sts-assume-role-with-saml-policy-arns", "bindings": BINDINGS, "steps": [
    step(1, "AssumeRoleWithSAML", "arn:aws:iam::{{account}}:role/{{policy_name}}", refused(NOT_A_POLICY)),
]}

OVER_LIMIT_CHECK = '''
from botocore.exceptions import ClientError

_MAX_ARNS = 10


def run(ctx):
    sts = ctx.client("sts")
    arns = []
    for i in range(1, _MAX_ARNS + 2):
        arns.append(f"arn:aws:iam::{ctx.account}:policy/p{i}")
    over = [{"arn": a} for a in arns]
    try:
        sts.assume_role_with_web_identity(RoleArn="r", RoleSessionName="s", WebIdentityToken="t", PolicyArns=over)
    except ClientError as exc:
        code, message = exc.response["Error"]["Code"], exc.response["Error"]["Message"]
    assert (code, message) == ("ValidationError", (
        "The limit of ARNs for the PolicyArns parameter was exceeded. "
        f"{_MAX_ARNS} ARNs can be requested at most in an API request."))
'''

MISSING_CHECK = '''
from botocore.exceptions import ClientError


def run(ctx):
    sts = ctx.client("sts")
    try:
        sts.assume_role(RoleArn="r", RoleSessionName="s", PolicyArns=[{"arn": "arn:aws:iam::1:policy/absent"}])
    except ClientError as exc:
        code, message = exc.response["Error"]["Code"], exc.response["Error"]["Message"]
    assert code == "ValidationError"
    assert message == "At least one Policy ARN in the PolicyArns parameter does not match an existing IAM Managed Policy ARN."
'''


def archive(files: dict[str, str], commit: str | None = COMMIT) -> bytes:
    buffer = io.BytesIO()
    headers = {"comment": commit} if commit else {}
    with tarfile.open(fileobj=buffer, mode="w:gz", format=tarfile.PAX_FORMAT, pax_headers=headers) as tar:
        for path, source in files.items():
            data = source.encode("utf-8")
            member = tarfile.TarInfo(f"suite-{COMMIT[:7]}/{path}")
            member.size = len(data)
            tar.addfile(member, io.BytesIO(data))
    return buffer.getvalue()


SUITE = {"wire/sts/assume-role-policy-arns.json": json.dumps(ASSUME_ROLE),
         "wire/sts/assume-role-with-saml-policy-arns.json": json.dumps(SAML),
         "behavioral/sts/check_web_identity_eleventh_arn.py": OVER_LIMIT_CHECK,
         "behavioral/sts/check_missing_policy.py": MISSING_CHECK,
         "behavioral/sts/check_unrelated.py": "def run(ctx):\n    pass\n"}


def built(suite: dict[str, str] = SUITE) -> dict:
    return f.build(f.sources(lambda url: archive(suite)).__getitem__)


def test_each_recorded_answer_is_placed_by_what_its_request_named():
    # Catches: an ARN breaking the constraints placed in a class, or the type read from something STS did not accept.
    document = built()
    assert document["_source"]["commit"] == COMMIT
    assert document["type"] == {"namespace": "iam", "type": "policy",
                                "format": "arn:${Partition}:iam::${Account}:policy/${PolicyNameWithPath}",
                                "variable": "PolicyNameWithPath"}
    assert (document["bounds"]["path"], document["bounds"]["name"]) == (512, 128)
    assert [(answer["operation"], answer["step"], answer["class"]) for answer in document["answers"]] == [
        ("AssumeRole", 2, "accepted"), ("AssumeRole", 3, "accepted"), ("AssumeRole", 4, "constraint"),
        ("AssumeRole", 5, "notOfType"), ("AssumeRole", 6, "unparsed"), ("AssumeRole", 7, "noSuch"),
        ("AssumeRoleWithSAML", 1, "notOfType")]
    assert document["answers"][0]["madeBy"] == ["iam:CreatePolicy"]
    assert document["answers"][1]["samples"] == ["arn:aws:iam::000000000000:policy/probe-00000000"]


def test_each_operation_keeps_one_answer_for_each_class_the_suite_records_it_answering():
    # Catches: the refused ARN left in a message rather than written {arn}, or a check's refusal given no status.
    refusals = built()["refusals"]
    assert refusals == {
        "AssumeRole": {
            "noSuch": {"status": 400, "code": "ValidationError", "message": NO_SUCH},
            "notOfType": {"status": 400, "code": "ValidationError", "message": NOT_A_POLICY},
            "unparsed": {"status": 400, "code": "ValidationError",
                         "message": "PolicyDescriptorType(arn={arn}) is not a valid ARN"}},
        "AssumeRoleWithSAML": {"notOfType": {"status": 400, "code": "ValidationError", "message": NOT_A_POLICY}},
        "AssumeRoleWithWebIdentity": {"overLimit": {"status": 400, "code": "ValidationError",
                                                    "message": OVER_LIMIT}}}


def test_a_check_gives_how_many_arns_its_call_names_through_the_loop_that_appends_them():
    asserted = f.check("behavioral/sts/check_web_identity_eleventh_arn.py", OVER_LIMIT_CHECK,
                       f.limits(json.loads(f.STS_SHAPES.read_text(encoding="utf-8"))))
    assert asserted == [{"check": "behavioral/sts/check_web_identity_eleventh_arn.py",
                         "operation": "AssumeRoleWithWebIdentity", "count": 11, "code": "ValidationError",
                         "message": OVER_LIMIT}]


def test_a_character_the_pattern_admits_as_the_model_writes_it_is_no_constraint():
    # U+0084 lies in the range from 0 to U+10FF the model's five-digit escape gives the class read as written.
    shape = {"min": 20, "max": 2048, "pattern": "[\\u0009\\u000A\\u000D\\u0020-\\u007E\\u0085\\u00A0-\\uD7FF"
                                                "\\uE000-\\uFFFD\\u10000-\\u10FFFF]+"}
    assert not f.breaks(shape, "arn:aws:iam::000000000000:policy/p" + chr(0x84))
    assert f.breaks(shape, "arn:aws:iam::000000000000:policy/p" + chr(0x0B))
    assert f.breaks(shape, "arn:aws:iam::aws:po")


def test_two_answers_in_one_class_are_refused():
    other = dict(ASSUME_ROLE, steps=ASSUME_ROLE["steps"] + [
        step(8, "AssumeRole", "arn:aws:iam::aws:poli", refused("Something else."))])
    with pytest.raises(ValueError, match="answers notOfType both"):
        built(dict(SUITE, **{"wire/sts/assume-role-policy-arns.json": json.dumps(other)}))


def test_a_check_asserting_a_refusal_no_class_takes_is_refused():
    with pytest.raises(ValueError, match="which no class takes"):
        built(dict(SUITE, **{"behavioral/sts/check_missing_policy.py": MISSING_CHECK.replace("existing", "known")}))


def test_a_suite_whose_accepted_arns_give_no_one_type_is_refused():
    accepted_none = dict(ASSUME_ROLE, steps=[each for each in ASSUME_ROLE["steps"] if each["output"]["status"] != 200])
    with pytest.raises(ValueError, match="not one type"):
        built(dict(SUITE, **{"wire/sts/assume-role-policy-arns.json": json.dumps(accepted_none)}))


def test_a_suite_naming_no_managed_session_policy_is_refused():
    with pytest.raises(ValueError, match="no recording of the suite names PolicyArns"):
        built({"behavioral/sts/check_unrelated.py": "def run(ctx):\n    pass\n"})
    with pytest.raises(ValueError, match="names no commit"):
        f.read_suite(archive(SUITE, commit=None), "PolicyArns")


def test_stale_says_whether_the_suite_now_gives_something_else():
    vendored = built()
    assert not f.vendored_sources.stale(json.loads(json.dumps(vendored)), built(), f.FIELDS)
    changed = dict(SAML, steps=[step(1, "AssumeRoleWithSAML", "arn:aws:iam::{{account}}:role/{{policy_name}}",
                                     refused("Another refusal."))])
    assert f.vendored_sources.stale(vendored, built(dict(SUITE, **{
        "wire/sts/assume-role-with-saml-policy-arns.json": json.dumps(changed)})), f.FIELDS)
