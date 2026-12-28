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
EVENTS = '''
class ArnGenerator:
    @classmethod
    def generate_arn(cls, partition, service, resource, include_account_id=True, region=None):
        if region is None:
            region = "${AWS::Region}"
        arn = "arn:{0}:{1}:{region}:"
        if include_account_id:
            arn += "${{AWS::AccountId}}:"
        arn += "{2}"
        return arn.format(partition, service, resource, region=region)


class PushEventSource(ResourceMacro):
    principal: str = None

    def _construct_permission(self, function, source_arn=None):
        lambda_permission = LambdaPermission("x")
        lambda_permission.Action = "lambda:InvokeFunction"
        lambda_permission.Principal = self.principal
        lambda_permission.SourceArn = source_arn
        return lambda_permission


class Rule(PushEventSource):
    resource_type = "CloudWatchEvent"
    principal = "events.amazonaws.com"

    def to_cloudformation(self, function):
        source_arn = rule.get_runtime_attr("arn")
        return self._construct_permission(function, source_arn=source_arn)


class BusRule(Rule):
    resource_type = "EventBridgeRule"


class Api(PushEventSource):
    resource_type = "Api"
    principal = "apigateway.amazonaws.com"

    def _get_permissions(self, function):
        permitted_stage = "*"
        return [self._get_permission(function, permitted_stage, self.suffix)]

    def _get_permission(self, function, stage, suffix):
        resource = "${__ApiId__}/${__Stage__}"
        if self.whole:
            resource += path
        else:
            resource += f"/{method}{path}"
        source_arn = fnSub(
            ArnGenerator.generate_arn(partition=partition, service="execute-api", resource=resource),
            {"__ApiId__": self.api, "__Stage__": stage},
        )
        return self._construct_permission(function, source_arn=source_arn)


class ApiGenerator:
    def _get_permission(self, name):
        lambda_permission = LambdaPermission(name)
        lambda_permission.Action = "lambda:InvokeFunction"
        lambda_permission.Principal = "apigateway.amazonaws.com"
        lambda_permission.SourceArn = fnSub("arn:${AWS::Partition}:execute-api:" + self.api_id + "/authorizers/*")
        return lambda_permission


class SQSQueuePolicies:
    @staticmethod
    def rule_policy(rule_arn, queue_arn):
        return {"Resource": queue_arn, "Condition": {"ArnEquals": {"aws:SourceArn": rule_arn}}}
'''
# A state machine's events have the types of a function's, and invoke none.
STATE_MACHINE_EVENTS = '''
class Api(EventSource):
    resource_type = "Api"
    principal = "states.amazonaws.com"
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


def translator(policies: str = POLICIES, resources: str = RESOURCES, events: str = EVENTS) -> bytes:
    return archive(**{"aws_sam_translator-1.0.0/samtranslator/model/iam.py": policies,
                      "aws_sam_translator-1.0.0/samtranslator/model/sam_resources.py": resources,
                      "aws_sam_translator-1.0.0/samtranslator/model/eventsources/push.py": events,
                      "aws_sam_translator-1.0.0/samtranslator/model/stepfunctions/events.py": STATE_MACHINE_EVENTS,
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
        "ApiGenerator._get_permission": {
            "Action": "lambda:InvokeFunction", "Principal": "apigateway.amazonaws.com",
            "SourceArn": ["arn:${AWS::Partition}:execute-api:${api_id}/authorizers/*"]},
        "PushEventSource._construct_permission": {"Action": "lambda:InvokeFunction"},
        "SamFunction._construct_url_permission": {"Action": "lambda:InvokeFunctionUrl", "Principal": "*"}}
    assert built["queuePolicies"] == {"rule_policy": {
        "Resource": "${queue_arn}", "Condition": {"ArnEquals": {"aws:SourceArn": "${rule_arn}"}}}}


def test_copies_who_each_event_lets_in_and_every_form_of_the_source_arn_it_writes():
    api = "arn:${AWS::Partition}:execute-api:${AWS::Region}:${AWS::AccountId}:${__ApiId__}/*"

    assert f.build(pypi(translator()))["eventPermissions"] == {
        "Api": {"Principal": "apigateway.amazonaws.com", "SourceArn": [api + "${path}", api + "/${method}${path}"]},
        "CloudWatchEvent": {"Principal": "events.amazonaws.com"},
        "EventBridgeRule": {"Principal": "events.amazonaws.com"},
    }


@pytest.mark.parametrize("old, new, message", [
    ('    principal = "events.amazonaws.com"\n', "", "the event Rule gives no principal or type"),
    ('"EventBridgeRule"', '"CloudWatchEvent"', "two classes give the permission of an event of type CloudWatchEvent"),
    ("{method}{path}", "{method.upper()}{path}", "is no text this script reads"),
    ("resource=resource),", "resource=resource, region=region),", "makes a source ARN by"),
    ("resource=resource),", "resource=other),", "of a resource this script does not read"),
    ("return arn.format(partition, service, resource, region=region)", "return arn", "makes an ARN some way"),
    ("class ArnGenerator", "class Arns", "0 ArnGenerator.generate_arn, not one"),
    ("class SQSQueuePolicies", "class Queues", "0 queue policies"),
])
def test_refuses_an_event_or_a_source_arn_it_does_not_read(old, new, message):
    assert EVENTS.count(old) == 1
    with pytest.raises(ValueError, match=message):
        f.build(pypi(translator(events=EVENTS.replace(old, new))))


def test_keeps_the_stage_a_name_where_the_calls_do_not_agree_on_it():
    events = EVENTS.replace("    def _get_permission(self, function, stage",
                            "    def other(self, function):\n"
                            "        return self._get_permission(function, \"Prod\", None)\n\n"
                            "    def _get_permission(self, function, stage")

    assert all("${__ApiId__}/${__Stage__}" in source
               for source in f.build(pypi(translator(events=events)))["eventPermissions"]["Api"]["SourceArn"])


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
