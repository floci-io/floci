#!/usr/bin/env python3
"""Tests for fetch_iam_validation_answers.py, on recordings and checks laid out as AWS's evaluation suite lays them out,
against botocore's IAM and STS models."""

from __future__ import annotations

import io
import json
import tarfile

import pytest

import fetch_iam_validation_answers as f

COMMIT = "c" * 40
EMULATOR_COMMIT = "d" * 40
MODELS, PROVENANCE = f.service_models()

README = "Every fidelity test was verified against at least two sandboxed AWS accounts.\n"


def step(operation: str, request: dict, message: str, code: str = "ValidationError", service: str = "iam") -> dict:
    """A step of a wire fidelity test: a Query request and the error it was answered with."""
    return {"service": service, "operation": operation, "input": {"body": {"Action": operation, **request}},
            "output": {"status": 400, "body": {"ErrorResponse": {"Error": {"Code": code, "Message": message}}}}}


def recording(*steps: dict, bindings: list | None = None) -> str:
    return json.dumps({"bindings": bindings or [], "steps": list(steps)})


TAG_KEYS = ("1 validation error detected: Value at 'tagKeys' failed to satisfy constraint: Member must satisfy "
            "constraint: [Member must have length less than or equal to 128, Member must have length greater than or "
            "equal to 1, Member must satisfy regular expression pattern: [\\p{L}\\p{Z}\\p{N}_.:/=+\\-@]+, Member must "
            "not be null]")
ALIAS = ("The specified value for accountAlias is invalid. It must be a minimum length of 3 characters and maximum "
         "length of 63 characters, contain only digits, lowercase letters, and hyphens (-), but cannot begin or end "
         "with a hyphen.")
UNTAG = recording(step("UntagUser", {"UserName": "u", "TagKeys.member.1": "a#b"}, TAG_KEYS),
                  step("UntagUser", {"UserName": "u"}, "User u cannot be found.", code="NoSuchEntity"))
USER = recording(
    step("CreateUser", {"UserName": "{{long_name}}"},
         "2 validation errors detected: Value '{{long_name}}' at 'userName' failed to satisfy constraint: Member must "
         "have length less than or equal to 64; Value null at 'path' failed to satisfy constraint: Member must not be "
         "null"),
    step("GetUser", {"UserName": "{{generated}}"},
         "1 validation error detected: Value at 'userName' failed to satisfy constraint: Member must satisfy regular "
         "expression pattern: [\\w+=,.@-]+"),
    bindings=[{"name": "prefix", "pinned": "x" * 60}, {"name": "long_name", "pinned": "{{prefix}}yyyyy"},
              {"name": "generated", "generator": "uuid"}])
ALIASES = recording(step("CreateAccountAlias", {"AccountAlias": "q7"}, ALIAS),
                    step("CreateAccountAlias", {"AccountAlias": "Bad-Alias"},
                         "Alias Bad-Alias is not valid for account {{account}}."))
EMPTY_KEYS = "The provided tag keys must not be null/empty."
UNTAG = UNTAG.replace('"steps": [', '"steps": [' + json.dumps(
    step("UntagPolicy", {"PolicyArn": "{{policy_arn}}", "TagKeys": ""}, EMPTY_KEYS, code="InvalidInput")) + ", ", 1)
ROLE = recording(step("AssumeRole", {"RoleArn": "arn:aws:iam::123456789012:role/r", "RoleSessionName": "s",
                                     "DurationSeconds": "10"},
                      "1 validation error detected: Value '10' at 'durationSeconds' failed to satisfy constraint: "
                      "Member must have value greater than or equal to 900", service="sts"))

# A check writing a clause alone, one formatting the bound it breaks, the count before its clauses as a string of its
# own, an assertion message, and a clause naming a member no operation it calls has: another service's.
CHECK_ENCODING = '''
def run(ctx):
    expected = {
        "Value at 'encoding' failed to satisfy constraint: Member must satisfy enum value set: [SSH, PEM]",
        f"Value at 'sSHPublicKeyId' failed to satisfy constraint: Member must have length {kind} than or equal to {n}",
    }
    assert message.startswith("2 validation errors detected: "), f"got {message}"
    assert "Value at 'bucket' failed to satisfy constraint: Member must not be null" not in message
'''
CHECK_NAME = '''
def run(ctx):
    assert message == ("The specified value for roleName is invalid. It must contain only alphanumeric characters "
                       "and/or the following: +=,.@_-")
'''
CHECKS = {
    "behavioral/iam/check_encoding.py": ["iam:GetSSHPublicKey", "iam:UploadSSHPublicKey", "s3:CreateBucket"],
    "behavioral/iam/check_name.py": ["iam:CreateRole", "iam:GetRole", "iam:CreateUser"],
}


def manifest(checks: dict[str, list[str]]) -> str:
    return "\n".join(json.dumps({"kind": "behavioral", "path": path, "operations": operations})
                     for path, operations in checks.items()) + "\n"


SUITE = {
    "README.md": README,
    "manifest.jsonl": manifest(CHECKS),
    "wire/iam/untag.json": UNTAG,
    "wire/iam/user.json": USER,
    "wire/iam/aliases.json": ALIASES,
    "wire/sts/role.json": ROLE,
    "behavioral/iam/check_encoding.py": CHECK_ENCODING,
    "behavioral/iam/check_name.py": CHECK_NAME,
    # Another service's recording is not read.
    "wire/s3/bucket.json": recording(step("CreateBucket", {}, "1 validation error detected: Value at 'x' failed to "
                                          "satisfy constraint: Member must not be null", service="s3")),
}


STATE = '''
pub use supplied_tags::*;
'''
SUPPLIED_TAGS = '''
/// "The provided tag keys must not be null/empty." in a comment is not read.
pub const EMPTY_TAG_KEY_MESSAGE: &str = "The provided tag keys must not be null/empty.";
pub const RESERVED_MESSAGE: &str = "The provided tag keys must not start with \\
     any case of \\"aws:\\".";

pub fn removed_tag_key_refusal<'a, I: IntoIterator<Item = &'a str>>(
    keys: I,
) -> Option<&'static str> {
    let keys: Vec<&str> = keys.into_iter().collect();
    if keys.is_empty() {
        return Some(EMPTY_TAG_KEY_MESSAGE);
    }
    if reserved(&keys) {
        return Some(RESERVED_MESSAGE);
    }
    None
}

pub fn other_refusal(value: &str) -> Option<&'static str> {
    Some(RESERVED_MESSAGE)
}
'''


def untag(operation: str, refuser: str = "removed_tag_key_refusal", field: str = "tag_keys") -> str:
    """An untag handler answering what a function of the state module gives for its key list, as the emulator does."""
    return f'''
        if let Some(refusal) =
            crate::state::{refuser}(input.{field}.iter().map(String::as_str))
        {{
            return Err({operation}ErrorModeled::InvalidInputException(
                InvalidInputException {{
                    message: Some(refusal.to_string()),
                }},
            )
            .into());
        }}
'''


HANDLERS = {
    "untag_policy.rs": untag("UntagPolicy"),
    "untag_role.rs": untag("UntagRole"),
    # A refusal giving no message the suite records for a list sent empty is not read.
    "tag_role.rs": untag("TagRole", "other_refusal", "tags"),
}


def pages(handlers: dict[str, str] = HANDLERS):
    listing = json.dumps([{"name": name, "type": "file"} for name in [*handlers, "mod.rs"]])
    read = {f.emulator.LISTING: listing, f.emulator.STATE: STATE,
            f.emulator.SUBMODULES + "supplied_tags.rs": SUPPLIED_TAGS,
            **{f.emulator.RAW + "ops/" + name: text for name, text in handlers.items()}}

    def fetch(url: str) -> str:
        """GitHub as the fetcher reads the emulator: the branch head's commit, and each file only at that commit."""
        if url == f.emulator.HEAD:
            return json.dumps({"sha": EMULATOR_COMMIT})
        branch = url.replace(f"/aws-emulator/{EMULATOR_COMMIT}/", "/aws-emulator/main/").removesuffix(
            f"?ref={EMULATOR_COMMIT}")
        if branch == url:
            raise AssertionError(f"read at the branch, not at its commit: {url}")
        return read[branch]
    return fetch


def archive(suite: dict[str, str], commit: str | None = COMMIT) -> bytes:
    """The suite's archive as GitHub serves it: one top directory, and the commit in the pax header."""
    buffer = io.BytesIO()
    headers = {"comment": commit} if commit else {}
    with tarfile.open(fileobj=buffer, mode="w:gz", format=tarfile.PAX_FORMAT, pax_headers=headers) as tar:
        for path, source in suite.items():
            data = source.encode("utf-8")
            member = tarfile.TarInfo(f"suite-{COMMIT[:7]}/{path}")
            member.size = len(data)
            tar.addfile(member, io.BytesIO(data))
    return buffer.getvalue()


def built(suite: dict[str, str] = SUITE, handlers: dict[str, str] = HANDLERS) -> dict:
    payload = archive(suite)
    return f.build(f.sources(pages(handlers), lambda url: payload).__getitem__, MODELS, PROVENANCE)


def source(path: str) -> list[str]:
    return [f"{f.SUITE}/blob/main/{path}"]


def test_each_member_a_message_in_the_validation_layer_s_form_names_is_read_with_its_value_and_constraints():
    iam = built()["services"]["iam"]

    assert iam["violations"]["UntagUser"] == [{
        "path": "tagKeys", "quoted": False, "status": 400, "sources": source("wire/iam/untag.json"),
        "constraints": [{"members": [{"maxLength": 128}, {"minLength": 1},
                                     {"pattern": "[\\p{L}\\p{Z}\\p{N}_.:/=+\\-@]+"}, {"notNull": True}]}]}]
    # A pinned binding is put in, one binding inside another too; a null is quoted and sends no value.
    assert iam["violations"]["CreateUser"] == [
        {"path": "userName", "quoted": True, "value": "x" * 60 + "yyyyy", "status": 400,
         "sources": source("wire/iam/user.json"), "constraints": [{"maxLength": 64}]},
        {"path": "path", "quoted": True, "status": 400, "sources": source("wire/iam/user.json"),
         "constraints": [{"notNull": True}]}]
    # A generated binding pins no value.
    assert iam["violations"]["GetUser"] == [{
        "path": "userName", "quoted": False, "status": 400, "sources": source("wire/iam/user.json"),
        "constraints": [{"pattern": "[\\w+=,.@-]+"}]}]


def test_a_sentence_and_any_other_answer_are_read_by_the_operation_answering_them():
    iam = built()["services"]["iam"]

    assert iam["sentences"]["CreateAccountAlias"] == [{
        "member": "AccountAlias", "template": ALIAS.replace("accountAlias", "{member}"), "value": "q7",
        "status": 400, "sources": source("wire/iam/aliases.json")}]
    # A value the request sent is written by the member sending it, the rest of the message kept as answered.
    assert iam["answers"]["CreateAccountAlias"] == [{
        "message": "Alias {AccountAlias} is not valid for account {{{{account}}}}.", "status": 400,
        "sources": source("wire/iam/aliases.json")}]
    assert "UntagUser" not in iam["answers"]


def test_every_answer_in_another_code_is_kept_by_the_operation_answering_it():
    refusals = built()["services"]["iam"]["refusals"]

    # A value of one letter is left in the message, as it cannot be told from the message's own letters.
    assert refusals["UntagUser"] == [{"code": "NoSuchEntity", "message": "User u cannot be found.",
                                      "status": 400, "sources": source("wire/iam/untag.json")}]
    assert refusals["UntagPolicy"][0]["message"] == EMPTY_KEYS


def test_a_list_sent_empty_is_answered_on_each_operation_the_emulator_answers_it_on_through_the_same_function():
    empty = built()["services"]["iam"]["emptyLists"]
    answer = {"member": "TagKeys", "code": "InvalidInput", "message": EMPTY_KEYS, "status": 400}

    assert empty == {
        "UntagPolicy": [{**answer, "sources": source("wire/iam/untag.json") + [
            f.emulator.RAW + "ops/untag_policy.rs"]}],
        # botocore lists no InvalidInputException on UntagRole; the emulator answers one, in botocore's shape.
        "UntagRole": [{**answer, "sources": [f.emulator.RAW + "ops/untag_role.rs"]}],
    }


def test_an_emulator_refusal_read_for_no_one_member_stops_the_build():
    handlers = dict(HANDLERS, **{"untag_user.rs": untag("UntagUser", field="user_name.iter().chain(input.tag_keys")})
    with pytest.raises(ValueError, match="not one member"):
        built(handlers=handlers)


def test_sts_answers_are_read_as_iam_s_are():
    assert built()["services"]["sts"]["violations"]["AssumeRole"] == [{
        "path": "durationSeconds", "quoted": True, "value": "10", "status": 400,
        "constraints": [{"minValue": 900}], "sources": source("wire/sts/role.json")}]


def test_a_check_s_answer_is_kept_with_the_operations_it_calls_whose_request_has_the_member():
    checks = built()["checks"]

    assert checks == [
        {"field": "sentences", "member": "RoleName",
         "template": "The specified value for {member} is invalid. It must contain only alphanumeric characters "
                     "and/or the following: +=,.@_-", "operations": ["iam:CreateRole", "iam:GetRole"],
         "sources": source("behavioral/iam/check_name.py")},
        {"field": "violations", "path": "encoding", "quoted": False,
         "constraints": [{"enum": ["SSH", "PEM"]}], "operations": ["iam:GetSSHPublicKey"],
         "sources": source("behavioral/iam/check_encoding.py")},
        {"field": "violations", "path": "sSHPublicKeyId", "quoted": False,
         "constraints": [{"lengthBound": None}], "operations": ["iam:GetSSHPublicKey"],
         "sources": source("behavioral/iam/check_encoding.py")},
    ]


def test_an_answer_recorded_twice_is_kept_once_with_each_source():
    suite = dict(SUITE, **{"wire/iam/untag2.json": UNTAG})

    assert built(suite)["services"]["iam"]["violations"]["UntagUser"][0]["sources"] == (
        source("wire/iam/untag.json") + source("wire/iam/untag2.json"))


@pytest.mark.parametrize("message", [
    "1 validation error detected: Value at 'userName' failed to satisfy constraint: Member must be shorter",
    "1 validation error detected: Value at 'userName' failed to satisfy constraint: Member must not be null; stray",
])
def test_a_constraint_or_a_message_not_read_whole_stops_the_build(message):
    suite = dict(SUITE, **{"wire/iam/odd.json": recording(step("GetUser", {"UserName": "u"}, message))})
    with pytest.raises(ValueError, match="not read"):
        built(suite)


def test_a_header_whose_clause_is_in_another_form_is_kept_as_an_other_answer():
    message = "1 validation error detected: Invalid value at 'userName'"
    suite = dict(SUITE, **{"wire/iam/odd.json": recording(step("GetUser", {"UserName": "u"}, message))})

    assert built(suite)["services"]["iam"]["answers"]["GetUser"][0]["message"] == message


def test_a_check_the_manifest_lists_not_stops_the_build():
    with pytest.raises(ValueError, match="lists no check"):
        built(dict(SUITE, **{"behavioral/iam/check_unlisted.py": CHECK_NAME}))


def test_the_validation_layer_s_code_is_the_one_its_recorded_messages_are_answered_in():
    assert f.validation_code(SUITE) == "ValidationError"
    other = recording(step("UntagUser", {"UserName": "u", "TagKeys.member.1": "a#b"}, TAG_KEYS, code="InvalidInput"))
    with pytest.raises(ValueError, match=r"in \['InvalidInput', 'ValidationError'\], not in one code"):
        built(dict(SUITE, **{"wire/iam/other.json": other}))


def test_a_service_with_no_recorded_answer_in_the_validation_layer_s_form_stops_the_build():
    with pytest.raises(ValueError, match="records no sts answer"):
        built({path: text for path, text in SUITE.items() if path != "wire/sts/role.json"})


def test_a_readme_no_longer_saying_each_test_was_verified_against_aws_stops_the_build():
    with pytest.raises(ValueError, match="verified against AWS"):
        built(dict(SUITE, **{"README.md": "Fidelity tests.\n"}))


def test_an_archive_naming_no_commit_stops_the_build():
    with pytest.raises(ValueError, match="names no commit"):
        f.read_suite(archive(SUITE, commit=None))


def test_verify_compares_the_answers_and_not_the_commit(tmp_path, monkeypatch):
    output = tmp_path / "iam-validation-answers.json"
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "service_models", lambda: (MODELS, PROVENANCE))
    payload = archive(SUITE)
    assert f.main([], fetch=pages(), fetch_archive=lambda url: payload) == 0
    assert json.loads(output.read_text(encoding="utf-8"))["_source"]["emulatorCommit"] == EMULATOR_COMMIT
    assert f.main(["--verify"], fetch=pages(), fetch_archive=lambda url: archive(SUITE, commit="e" * 40)) == 0
    changed = dict(SUITE, **{"wire/iam/aliases.json": ALIASES.replace("maximum length of 63", "maximum length of 64")})
    assert f.main(["--verify"], fetch=pages(), fetch_archive=lambda url: archive(changed)) == 1


def test_the_vendored_file_holds_what_iam_and_sts_answer_a_member_breaking_its_constraints():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))

    untag = vendored["services"]["iam"]["violations"]["UntagInstanceProfile"]
    assert any(entry["path"] == "tagKeys" and {"notNull": True} in held["members"]
               for entry in untag for held in entry["constraints"] if "members" in held)
    assert vendored["services"]["iam"]["sentences"]["CreateAccountAlias"][0]["template"].startswith(
        "The specified value for {member} is invalid.")
    assert vendored["services"]["iam"]["emptyLists"]["UntagRole"][0]["message"] == EMPTY_KEYS
    assert vendored["_source"]["license"] == "CC0-1.0 (the suite and the emulator)"
    assert len(vendored["_source"]["emulatorCommit"]) == 40 and set(vendored["_source"]["emulatorCommit"]) <= set(
        "0123456789abcdef")
    assert all(called.split(":", 1)[0] in ("iam", "sts") for entry in vendored["checks"]
               for called in entry["operations"])
