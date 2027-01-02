#!/usr/bin/env python3
"""Tests for fetch_iam_quota_refusals.py, on recordings and checks laid out as AWS's evaluation suite lays them out, and
on handlers and a state module written as AWS's emulator writes its IAM crate."""

from __future__ import annotations

import io
import json
import tarfile

import pytest

import fetch_iam_quota_refusals as f

COMMIT = "c" * 40
EMULATOR_COMMIT = "d" * 40
MODEL, PROVENANCE = f.iam_model()

README = "Every fidelity test was verified against at least two sandboxed AWS accounts.\n"

# A check asserting a quota the emulator names otherwise, one asserting the tag limit, one an inline policy's size in
# an f-string naming the user, one the MFA quota's wording with no value, and an assertion message that is no answer.
CHECK_CREDENTIALS = '''
def run(ctx):
    iam = ctx.client("iam")
    expected = "Cannot exceed quota for ContextSpecificCredentialsPerUserPerContext: 2"
    assert all(message == expected for message in messages), f"expected {expected!r}, got {messages}"
'''
CHECK_TAGS = '''
def run(ctx):
    assert message == "The number of tags has reached the maximum limit."
'''
CHECK_INLINE = '''
def run(ctx):
    assert message == f"Maximum policy size of 2048 bytes exceeded for user {user}"
'''
CHECK_MFA = '''
_QUOTA_MESSAGE = "Cannot exceed quota limit for MFADevicesPerUser"
'''
CHECK_POLICIES = '''
def run(ctx):
    assert message == f"Cannot exceed quota for PoliciesPerGroup: {limit}"
'''


def recording(*steps: tuple[str, str, str]) -> str:
    """A wire fidelity test of IAM, each step an operation answered with a code and a message."""
    return json.dumps({"steps": [{"service": "iam", "operation": operation, "output": {"status": 409, "body": {
        "ErrorResponse": {"Error": {"Code": code, "Message": message}}}}} for operation, code, message in steps]})


VERSIONS = recording(("CreatePolicyVersion", "LimitExceeded", "A managed policy can have up to 5 versions. Before you "
                      "create a new version, you must delete an existing version."),
                     ("AddRoleToInstanceProfile", "LimitExceeded",
                      "Cannot exceed quota for InstanceSessionsPerInstanceProfile: 1"),
                     ("CreateRole", "EntityAlreadyExists", "Role with name r already exists."))


def manifest(checks: dict[str, list[str]]) -> str:
    return "\n".join(json.dumps({"kind": "behavioral", "path": path, "operations": operations})
                     for path, operations in checks.items()) + "\n"


CHECKS = {
    "behavioral/iam/check_credentials.py": ["iam:CreateServiceSpecificCredential", "iam:CreateUser",
                                            "sts:GetCallerIdentity"],
    "behavioral/iam/check_tags.py": ["iam:TagUser"],
    "behavioral/iam/check_inline.py": ["iam:PutUserPolicy"],
    "behavioral/iam/check_mfa.py": ["iam:EnableMFADevice", "iam:CreateVirtualMFADevice"],
    "behavioral/iam/check_policies.py": ["iam:AttachGroupPolicy"],
}

SUITE = {
    "README.md": README,
    "manifest.jsonl": manifest(CHECKS),
    "behavioral/iam/check_credentials.py": CHECK_CREDENTIALS,
    "behavioral/iam/check_tags.py": CHECK_TAGS,
    "behavioral/iam/check_inline.py": CHECK_INLINE,
    "behavioral/iam/check_mfa.py": CHECK_MFA,
    "behavioral/iam/check_policies.py": CHECK_POLICIES,
    # A deployed app is no check, and the manifest names none.
    "behavioral/iam/deployments/app/app.py": 'MESSAGE = "Cannot exceed quota for Apps: 1"\n',
    "wire/iam/versions.json": VERSIONS,
}

STATE = '''
pub use saml::*;
pub use roles::*;

/// "Cannot exceed quota for Comments: 1" in a comment is not read.
pub const MAX_ACCESS_KEYS_PER_USER: usize = 2;
pub const MAX_THUMBPRINTS_PER_OPEN_ID_CONNECT_PROVIDER: usize = 5;
pub const MAX_POLICY_VERSIONS: usize = 5;
pub const MAX_USER_INLINE_POLICY_CHARACTERS: usize = 2_048;
pub const MAX_INLINE_POLICY_TEXT_CHARACTERS: usize = 131_072;
pub const MAX_SERVICE_SPECIFIC_CREDENTIALS_PER_SERVICE: usize = 2;
pub const MAX_ATTACHED_POLICIES_PER_GROUP: usize = 10;
pub const TAG_LIMIT_EXCEEDED_MESSAGE: &str = "The number of tags has reached the maximum limit.";
pub const INVALID_TAG_KEY: &str = "The tag key is not valid.";
pub const MFA_DEVICES_PER_USER_QUOTA_EXCEEDED: &str =
    "Cannot exceed quota limit for MFADevicesPerUser";

pub fn inline_policy_size_exceeded(quota: usize, entity_kind: &str, entity_name: &str) -> String {
    format!("Maximum policy size of {quota} bytes exceeded for {entity_kind} {entity_name}")
}

impl Store {
    pub fn arn(&self) -> String {
        format!("arn:{}", self.name)
    }
}
'''

ROLES = '''
pub const MAX_ROLE_TRUST_POLICY_CHARACTERS: usize = 2_048;

pub fn trust_policy_size_quota_exceeded(quota: usize) -> String {
    format!("Cannot exceed quota for ACLSizePerRole: {quota}")
}

fn named(name: &str) -> String {
    format!("role {name}")
}
'''

SAML = '''
pub const MAX_SIGNING_KEYS_PER_SAML_METADATA: usize = 10;
const KEYS_PER_SAML_PROVIDER_QUOTA: &str = "KeysPerSamlIdp";

pub fn saml_metadata_over_quota(metadata: &SamlMetadata) -> Option<String> {
    (metadata.keys > MAX_SIGNING_KEYS_PER_SAML_METADATA).then(|| {
        quota_exceeded(KEYS_PER_SAML_PROVIDER_QUOTA, MAX_SIGNING_KEYS_PER_SAML_METADATA)
    })
}

fn quota_exceeded(quota: &str, value: usize) -> String {
    format!("Cannot exceed quota for {quota}: {value}")
}

fn named(name: &str) -> String {
    format!("provider {name}")
}
'''


def answer(operation: str, shape: str, message: str) -> str:
    """A handler's refusal, as the emulator writes each."""
    return f'''
        return Err({operation}ErrorModeled::{shape}(
            {shape} {{
                message: Some({message}),
            }},
        )
        .into());
'''


HANDLERS = {
    "create_access_key.rs": "// format!(\"Cannot exceed quota for AccessKeysPerUser: {}\") in a comment is not read.\n"
                            + answer("CreateAccessKey", "LimitExceededException", '''format!(
                    "Cannot exceed quota for AccessKeysPerUser: {}",
                    crate::state::MAX_ACCESS_KEYS_PER_USER
                )'''),
    "create_open_id_connect_provider.rs": answer("CreateOpenIDConnectProvider", "LimitExceededException", '''format!(
                    "Cannot exceed quota for ThumbprintsPerOpenIdConnectProvider: {}",
                    crate::state::MAX_THUMBPRINTS_PER_OPEN_ID_CONNECT_PROVIDER
                )'''),
    "update_open_id_connect_provider_thumbprint.rs": answer(
        "UpdateOpenIDConnectProviderThumbprint", "InvalidInputException", '''format!(
                    "Cannot exceed quota for ThumbprintsPerOpenIdConnectProvider: {}",
                    crate::state::MAX_THUMBPRINTS_PER_OPEN_ID_CONNECT_PROVIDER
                )''') + answer("UpdateOpenIDConnectProviderThumbprint", "InvalidInputException", '''format!(
                    "Invalid OpenIDConnectProviderArn {}: the value is not an ARN",
                    input.open_id_connect_provider_arn
                )'''),
    "create_role.rs": answer("CreateRole", "LimitExceededException", '''crate::state::trust_policy_size_quota_exceeded(
                    crate::state::MAX_ROLE_TRUST_POLICY_CHARACTERS,
                )'''),
    "tag_user.rs": answer("TagUser", "InvalidInputException", "crate::state::INVALID_TAG_KEY.to_string()")
                   + answer("TagUser", "LimitExceededException",
                            "crate::state::TAG_LIMIT_EXCEEDED_MESSAGE.to_string()"),
    "put_user_policy.rs": answer("PutUserPolicy", "LimitExceededException",
                                 '''crate::state::inline_policy_size_exceeded(
                    crate::state::MAX_USER_INLINE_POLICY_CHARACTERS,
                    "user",
                    &input.user_name,
                )''') + answer("PutUserPolicy", "LimitExceededException", '''format!(
                    "The inline policies of user {} cannot hold more than {} characters of \\
                     policy text in this emulator",
                    input.user_name,
                    crate::state::MAX_INLINE_POLICY_TEXT_CHARACTERS
                )'''),
    "create_policy_version.rs": answer("CreatePolicyVersion", "LimitExceededException", '''format!(
                    "A managed policy can have up to {} versions. Before you create a new \\
                     version, you must delete an existing version.",
                    crate::state::MAX_POLICY_VERSIONS
                )'''),
    "enable_mfa_device.rs": answer("EnableMFADevice", "LimitExceededException", '''
                    crate::state::MFA_DEVICES_PER_USER_QUOTA_EXCEEDED.to_string(),
                '''),
    "create_saml_provider.rs": '''
        if let Some(message) = crate::state::saml_metadata_over_quota(&metadata) {''' + answer(
        "CreateSAMLProvider", "LimitExceededException", "message") + '''
        }
        if let Some(message) = crate::state::invalid_private_key_refusal(&key) {''' + answer(
        "CreateSAMLProvider", "InvalidInputException", "message") + "}\n",
    "update_saml_provider.rs": '''
        if let Some(message) = replacement
            .as_ref()
            .and_then(crate::state::saml_metadata_over_quota)
        {''' + answer("UpdateSAMLProvider", "LimitExceededException", "message") + "}\n",
    "create_service_specific_credential.rs": answer(
        "CreateServiceSpecificCredential", "LimitExceededException", '''format!(
                    "Cannot exceed quota for ServiceSpecificCredentialsPerUserPerService: {}",
                    crate::state::MAX_SERVICE_SPECIFIC_CREDENTIALS_PER_SERVICE
                )'''),
    "attach_group_policy.rs": answer("AttachGroupPolicy", "LimitExceededException", '''format!(
                    "Cannot exceed quota for PoliciesPerGroup: {}",
                    crate::state::MAX_ATTACHED_POLICIES_PER_GROUP
                )'''),
    "upload_ssh_public_key.rs": answer("UploadSSHPublicKey", "LimitExceededException",
                                       '"the IAM store is unavailable".to_string()'),
}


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


def pages(handlers: dict[str, str] = HANDLERS, state: str = STATE, saml: str = SAML, roles: str = ROLES):
    listing = json.dumps([{"name": name, "type": "file"} for name in [*handlers, "mod.rs"]]
                         + [{"name": "nested", "type": "dir"}])
    read = {f.LISTING: listing, f.STATE: state, f.SUBMODULES + "saml.rs": saml, f.SUBMODULES + "roles.rs": roles,
            **{f.RAW + "ops/" + name: text for name, text in handlers.items()}}
    return at_commit(read)


def at_commit(read: dict[str, str], commit: str | None = EMULATOR_COMMIT):
    """GitHub as the fetcher reads the emulator: the branch head's commit, and each file only at that commit."""
    def fetch(url: str) -> str:
        if url == f.HEAD:
            return json.dumps({"sha": commit} if commit else {"message": "Not Found"})
        branch = url.replace(f"/aws-emulator/{commit}/", "/aws-emulator/main/").removesuffix(f"?ref={commit}")
        if branch == url:
            raise AssertionError(f"read at the branch, not at its commit: {url}")
        return read[branch]
    return fetch


def built(suite: dict[str, str] = SUITE, **emulator) -> dict:
    payload = archive(suite)
    return f.build(f.sources(pages(**emulator), lambda url: payload).__getitem__, MODEL, PROVENANCE)


def test_every_quota_message_is_read_from_each_form_each_source_writes_it_in():
    quotas = built()["quotas"]
    assert {name: (quota["message"], quota["limit"], quota["operations"], quota["checked"])
            for name, quota in quotas.items()} == {
        "ACLSizePerRole": ("Cannot exceed quota for ACLSizePerRole: {limit}", 2048, ["CreateRole"], []),
        "AccessKeysPerUser": ("Cannot exceed quota for AccessKeysPerUser: {limit}", 2, ["CreateAccessKey"], []),
        "ContextSpecificCredentialsPerUserPerContext": (
            "Cannot exceed quota for ContextSpecificCredentialsPerUserPerContext: {limit}", 2, [],
            ["CreateServiceSpecificCredential", "CreateUser"]),
        "InstanceSessionsPerInstanceProfile": (
            "Cannot exceed quota for InstanceSessionsPerInstanceProfile: {limit}", 1, ["AddRoleToInstanceProfile"],
            []),
        "KeysPerSamlIdp": ("Cannot exceed quota for KeysPerSamlIdp: {limit}", 10,
                           ["CreateSAMLProvider", "UpdateSAMLProvider"], []),
        "MFADevicesPerUser": ("Cannot exceed quota limit for MFADevicesPerUser", None, ["EnableMFADevice"],
                              ["CreateVirtualMFADevice", "EnableMFADevice"]),
        "PoliciesPerGroup": ("Cannot exceed quota for PoliciesPerGroup: {limit}", 10, ["AttachGroupPolicy"],
                             ["AttachGroupPolicy"]),
        "ServiceSpecificCredentialsPerUserPerService": (
            "Cannot exceed quota for ServiceSpecificCredentialsPerUserPerService: {limit}", 2,
            ["CreateServiceSpecificCredential"], []),
        "ThumbprintsPerOpenIdConnectProvider": (
            "Cannot exceed quota for ThumbprintsPerOpenIdConnectProvider: {limit}", 5,
            ["CreateOpenIDConnectProvider", "UpdateOpenIDConnectProviderThumbprint"], []),
    }
    assert quotas["ContextSpecificCredentialsPerUserPerContext"]["sources"] == [
        f"{f.SUITE}/blob/main/behavioral/iam/check_credentials.py"]
    assert quotas["AccessKeysPerUser"]["sources"] == [f.RAW + "ops/create_access_key.rs"]


def test_each_operation_answers_in_the_error_its_handler_or_recording_names_with_botocore_s_code_and_status():
    errors = built()["errors"]
    assert errors["UpdateOpenIDConnectProviderThumbprint"] == {"code": "InvalidInput", "status": 400}
    assert errors["CreateOpenIDConnectProvider"] == {"code": "LimitExceeded", "status": 409}
    assert errors["AddRoleToInstanceProfile"] == {"code": "LimitExceeded", "status": 409}
    assert "CreateUser" not in errors


def test_every_other_limit_message_is_kept_by_its_operation_verified_where_the_suite_gives_it():
    limits = built()["limits"]
    assert limits["TagUser"] == [{"message": "The number of tags has reached the maximum limit.", "limit": None,
                                  "values": 0, "verified": True,
                                  "sources": [f.RAW + "ops/tag_user.rs",
                                              f"{f.SUITE}/blob/main/behavioral/iam/check_tags.py"]}]
    assert [(entry["message"], entry["limit"], entry["values"], entry["verified"])
            for entry in limits["PutUserPolicy"]] == [
        ("Maximum policy size of {limit} bytes exceeded for user {}", 2048, 1, True),
        ("The inline policies of user {} cannot hold more than {limit} characters of policy text in this emulator",
         131072, 1, False)]
    assert [(entry["message"], entry["limit"], entry["verified"], len(entry["sources"]))
            for entry in limits["CreatePolicyVersion"]] == [
        ("A managed policy can have up to {limit} versions. Before you create a new version, you must delete an "
         "existing version.", 5, True, 2)]
    assert limits["UploadSSHPublicKey"][0]["verified"] is False
    assert "UpdateOpenIDConnectProviderThumbprint" not in limits


def test_a_recording_s_limit_message_no_handler_words_is_kept_as_it_was_answered():
    suite = dict(SUITE, **{"wire/iam/groups.json": recording(
        ("AddUserToGroup", "LimitExceeded", "The maximum number of groups per user is exceeded for user: u."))})
    assert built(suite)["limits"]["AddUserToGroup"][0]["message"] == (
        "The maximum number of groups per user is exceeded for user: u.")


def test_a_limit_answer_in_a_form_not_read_stops_the_build():
    handlers = dict(HANDLERS, **{"tag_role.rs": answer("TagRole", "LimitExceededException",
                                                       "crate::state::tag_refusal(&input)")})
    with pytest.raises(ValueError, match="in a form not read here"):
        built(handlers=handlers)


def test_a_quota_message_outside_an_error_of_its_operation_stops_the_build():
    handlers = dict(HANDLERS, **{"tag_role.rs": 'let message = "Cannot exceed quota for TagsPerRole: 50";\n'})
    with pytest.raises(ValueError, match="outside an error of its operation"):
        built(handlers=handlers)


def test_a_quota_message_the_state_module_writes_in_a_form_not_read_stops_the_build():
    with pytest.raises(ValueError, match="no way read here"):
        built(state=STATE + 'pub static QUOTA: String = String::from("Cannot exceed quota for Statics: 1");\n')


def test_a_quota_message_the_state_module_words_and_no_handler_answers_stops_the_build():
    handlers = {name: text for name, text in HANDLERS.items() if name != "create_role.rs"}
    with pytest.raises(ValueError, match="no handler answers"):
        built(handlers=handlers)


def test_a_quota_given_two_values_stops_the_build():
    suite = dict(SUITE, **{"behavioral/iam/check_credentials.py": CHECK_CREDENTIALS.replace(": 2", ": 3")})
    suite["behavioral/iam/check_credentials2.py"] = CHECK_CREDENTIALS
    suite["manifest.jsonl"] = manifest(dict(CHECKS, **{"behavioral/iam/check_credentials2.py": []}))
    with pytest.raises(ValueError, match="two values"):
        built(suite)


def test_an_error_the_operation_s_model_lists_not_stops_the_build():
    handlers = dict(HANDLERS, **{"get_user.rs": answer("GetUser", "LimitExceededException",
                                                       "crate::state::TAG_LIMIT_EXCEEDED_MESSAGE.to_string()")})
    with pytest.raises(ValueError, match="lists no error"):
        built(handlers=handlers)


def test_a_check_the_manifest_lists_not_stops_the_build():
    suite = dict(SUITE, **{"behavioral/iam/check_unlisted.py": CHECK_TAGS})
    with pytest.raises(ValueError, match="lists no check"):
        built(suite)


def test_a_readme_no_longer_saying_each_test_was_verified_against_aws_stops_the_build():
    with pytest.raises(ValueError, match="verified against AWS"):
        built(dict(SUITE, **{"README.md": "Fidelity tests.\n"}))


@pytest.mark.parametrize("described", [0, 2])
def test_the_limit_error_is_the_one_botocore_says_describes_the_limit_exceeded(described):
    shapes = {name: dict(shape) for name, shape in MODEL["shapes"].items()}
    limited = [name for name, shape in shapes.items() if f.DESCRIBES_RE.search(shape.get("documentation", ""))]
    assert limited == ["LimitExceededException"]
    if described == 0:
        shapes["LimitExceededException"]["documentation"] = "<p>The request was rejected.</p>"
    else:
        shapes["NoSuchEntityException"]["documentation"] += " The error message describes the limit exceeded."
    payload = archive(SUITE)
    with pytest.raises(ValueError, match=f"says of {described} errors that the message describes the limit"):
        f.build(f.sources(pages(), lambda url: payload).__getitem__, {**MODEL, "shapes": shapes}, PROVENANCE)


def test_an_archive_naming_no_commit_stops_the_build():
    with pytest.raises(ValueError, match="names no commit"):
        f.read_suite(archive(SUITE, commit=None))


def test_comments_are_blanked_and_strings_kept():
    text = 'let a = "// kept"; // dropped\n/* a\nblock */ let b = \'"\';'
    blanked = f.code(text)
    assert '"// kept"' in blanked and "dropped" not in blanked and "block" not in blanked
    assert len(blanked) == len(text) and blanked.count("\n") == 2


def test_verify_compares_the_messages_and_not_the_commit(tmp_path, monkeypatch):
    output = tmp_path / "iam-quota-refusals.json"
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    payload = archive(SUITE)
    assert f.main([], fetch=pages(), fetch_archive=lambda url: payload) == 0
    assert f.main(["--verify"], fetch=pages(), fetch_archive=lambda url: archive(SUITE, commit="e" * 40)) == 0
    changed = dict(SUITE, **{"behavioral/iam/check_tags.py": CHECK_TAGS.replace("maximum limit", "limit")})
    assert f.main(["--verify"], fetch=pages(), fetch_archive=lambda url: archive(changed)) == 1


def test_the_vendored_file_holds_what_iam_answers_past_its_limits():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    quotas, limits, errors = vendored["quotas"], vendored["limits"], vendored["errors"]
    assert quotas["ClientIdsPerOpenIdConnectProvider"]["limit"] == 100
    assert quotas["ContextSpecificCredentialsPerUserPerContext"]["checked"]
    assert quotas["MFADevicesPerUser"]["message"] == "Cannot exceed quota limit for MFADevicesPerUser"
    assert errors["UpdateOpenIDConnectProviderThumbprint"] == {"code": "InvalidInput", "status": 400}
    assert [entry["message"] for entry in limits["TagUser"] if entry["verified"]] == [
        "The number of tags has reached the maximum limit."]
    for operation in ("PutUserPolicy", "PutRolePolicy", "PutGroupPolicy", "CreatePolicyVersion", "AddUserToGroup"):
        assert len([entry for entry in limits[operation] if entry["verified"]]) == 1, operation


def test_the_emulator_is_read_at_its_branch_head_commit_which_must_be_named():
    payload = archive(SUITE)
    assert f.build(f.sources(pages(), lambda url: payload).__getitem__, MODEL, PROVENANCE)["_source"][
        "emulatorCommit"] == EMULATOR_COMMIT
    with pytest.raises(ValueError, match="GitHub names no commit at the head of the emulator's branch"):
        f.sources(at_commit({}, None), lambda url: payload)
