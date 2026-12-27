#!/usr/bin/env python3
"""Tests for fetch_sam_policies.py, on modules in the layout of the SAM translator's."""

from __future__ import annotations

import io
import json
import tarfile

import pytest

import fetch_sam_policies as f

POLICIES = '''
class IAMRolePolicies:
    @classmethod
    def lambda_assume_role_policy(cls) -> dict[str, Any]:
        return {"Statement": [{"Action": ["sts:AssumeRole"], "Principal": {"Service": ["lambda.amazonaws.com"]}}]}

    @classmethod
    def s3_role_policy(cls, s3_arn: Any, logical_id: str) -> dict[str, Any]:
        """The policy of a bucket."""
        objects = {"Fn::Join": ["/", [s3_arn, "*"]]}
        return {"PolicyName": logical_id + "S3Policy", "Statement": [{"Action": "s3:PutObject", "Resource": objects}]}
'''
RESOURCES = '''
class SamFunction:
    def _add_policy(self, dest_config, logical_id, dest_arn):
        if dest_config:
            _type = dest_config.get("Type")
            if _type == "S3Bucket":
                return IAMRolePolicies.s3_role_policy(dest_arn, logical_id)
            if _type == "Other":
                return other(dest_arn)
        return {}

    def _construct_url_permission(self):
        permission = LambdaPermission(logical_id="x")
        permission.Action = "lambda:InvokeFunctionUrl"
        permission.Principal = "*"
        permission.SourceArn = source_arn
        return permission

    def _connector_permission(self, permissions):
        permission = LambdaPermission(logical_id="x")
        permission.Action = permissions["Action"]
        return permission

    def _something_else(self):
        self.Action = "not:APermission"
'''


def archive(**modules: str) -> bytes:
    held = io.BytesIO()
    with tarfile.open(fileobj=held, mode="w:gz") as tar:
        for name, source in modules.items():
            data = source.encode("utf-8")
            info = tarfile.TarInfo(name)
            info.size = len(data)
            tar.addfile(info, io.BytesIO(data))
    return held.getvalue()


def translator(policies: str = POLICIES, resources: str = RESOURCES) -> bytes:
    return archive(**{"aws_sam_translator-1.0.0/samtranslator/model/iam.py": policies,
                      "aws_sam_translator-1.0.0/samtranslator/model/sam_resources.py": resources,
                      "aws_sam_translator-1.0.0/tests/model/test_iam.py": "not python ("})


SDIST = "https://files.pythonhosted.org/aws_sam_translator-1.0.0.tar.gz"
RELEASES = {"urls": [{"packagetype": "bdist_wheel", "url": "https://files.pythonhosted.org/translator.whl"},
                     {"packagetype": "sdist", "url": SDIST}]}


def pypi(archived: bytes, releases: dict | None = None):
    return {f.RELEASES: json.dumps(releases or RELEASES).encode("utf-8"), SDIST: archived}.__getitem__


def test_copies_each_policy_the_destinations_taking_them_and_each_permission():
    built = f.build(pypi(translator()))

    assert built["rolePolicies"] == {
        "lambda_assume_role_policy": {
            "Statement": [{"Action": ["sts:AssumeRole"], "Principal": {"Service": ["lambda.amazonaws.com"]}}]},
        "s3_role_policy": {
            "PolicyName": "${logical_id}S3Policy",
            "Statement": [{"Action": "s3:PutObject", "Resource": {"Fn::Join": ["/", ["${s3_arn}", "*"]]}}]},
    }
    assert built["destinationPolicies"] == {"S3Bucket": "s3_role_policy"}
    assert built["functionPermissions"] == {
        "SamFunction._construct_url_permission": {"Action": "lambda:InvokeFunctionUrl", "Principal": "*"}}


@pytest.mark.parametrize("policies, message", [
    (POLICIES.replace('"s3:PutObject"', "action_of(s3_arn)"), "is no policy this script reads"),
    (POLICIES.replace('        objects = ', '        if s3_arn:\n            pass\n        objects = '),
     "does more than return a policy"),
    (POLICIES.replace("def s3_role_policy", "def renamed"), r"no policy for \['s3_role_policy'\]"),
])
def test_refuses_a_policy_it_does_not_read_whole(policies, message):
    with pytest.raises(ValueError, match=message):
        f.build(pypi(translator(policies=policies)))


def test_refuses_a_translator_laid_out_otherwise():
    with pytest.raises(ValueError, match="0 role policies"):
        f.build(pypi(translator(policies="")))
    with pytest.raises(ValueError, match="holds no module"):
        f.build(pypi(archive(**{"aws_sam_translator-1.0.0/README.md": "x"})))


def test_reads_the_source_of_the_last_release():
    built = f.build(pypi(translator()))

    assert built["_source"]["archive"] == SDIST
    with pytest.raises(ValueError, match="0 source archives, not one"):
        f.build(pypi(translator(), {"urls": RELEASES["urls"][:1]}))


@pytest.mark.parametrize("written, message", [
    ("""            if _type == "Queue":
                arn = dest_arn
                return IAMRolePolicies.s3_role_policy(arn, logical_id)
            if _type == "Other":""", "takes 2 policies, 1 of them for a destination type"),
    ("""            if _type in ("Queue", "Topic"):
                return IAMRolePolicies.s3_role_policy(dest_arn, logical_id)
            if _type == "Other":""", "takes 2 policies, 1 of them for a destination type"),
])
def test_refuses_a_destination_it_does_not_read(written, message):
    with pytest.raises(ValueError, match=message):
        f.build(pypi(translator(resources=RESOURCES.replace("""            if _type == "Other":""", written))))


@pytest.mark.parametrize("later", ["action_of(auth)", "'lambda:InvokeFunction'"])
def test_refuses_a_permission_given_another_action_later(later):
    resources = RESOURCES.replace("""        permission.Principal = "*"
""", f"""        permission.Principal = "*"
        if auth:
            permission.Action = {later}
""")
    with pytest.raises(ValueError, match="gives a function permission the actions .*, not one"):
        f.build(pypi(translator(resources=resources)))


def test_writes_the_file_then_verifies_it(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "sam-policies.json")
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)

    assert f.main([], fetch=pypi(translator())) == 0
    assert f.main(["--verify"], fetch=pypi(translator())) == 0
    changed = translator(policies=POLICIES.replace("s3:PutObject", "s3:PutObjectAcl"))
    assert f.main(["--verify"], fetch=pypi(changed)) == 1
    assert "no longer matches" in capsys.readouterr().err


def test_the_vendored_file_gives_a_policy_for_each_destination():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))

    assert set(vendored["destinationPolicies"].values()) <= set(vendored["rolePolicies"])
    assert all(vendored[field] for field in f.FIELDS)
