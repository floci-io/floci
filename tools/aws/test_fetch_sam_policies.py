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

    @classmethod
    def dead_letter_queue_policy(cls, action: Any, resource: Any) -> dict[str, Any]:
        return {"PolicyName": "DeadLetterQueuePolicy", "Statement": [{"Action": action, "Resource": resource}]}
'''
RESOURCES = '''
from samtranslator.model.lambda_ import LAMBDA_TRACING_CONFIG_DISABLED
from samtranslator.model.xray_utils import get_xray_managed_policy_name


class SamFunction:
    dead_letter_queue_policy_actions = {"SQS": "sqs:SendMessage", "SNS": "sns:Publish"}
    property_types = {"DeadLetterQueue": PropertyType(False, IS_DICT)}

    def _construct_role(self, intrinsics_resolver):
        managed_policy_arns = (
            [ArnGenerator.generate_aws_managed_policy_arn("service-role/Durable")]
            if self.DurableConfig
            else [ArnGenerator.generate_aws_managed_policy_arn("service-role/Basic")]
        )
        tracing = intrinsics_resolver.resolve_parameter_refs(self.Tracing)
        if self.Tracing and tracing != LAMBDA_TRACING_CONFIG_DISABLED:
            managed_policy_name = get_xray_managed_policy_name()
            managed_policy_arns.append(ArnGenerator.generate_aws_managed_policy_arn(managed_policy_name))
        if self.VpcConfig:
            managed_policy_arns.append(ArnGenerator.generate_aws_managed_policy_arn("service-role/Vpc"))
        policies = []
        if self.DeadLetterQueue:
            policies.append(IAMRolePolicies.dead_letter_queue_policy(
                self.dead_letter_queue_policy_actions[self.DeadLetterQueue["Type"]],
                self.DeadLetterQueue["TargetArn"],
            ))
        return policies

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
INTRINSICS = '''
def fnGetAtt(logical_name, attribute_name):
    return {"Fn::GetAtt": [logical_name, attribute_name]}


def ref(logical_name):
    return {"Ref": logical_name}


def fnSub(string, variables=None):
    if variables:
        return {"Fn::Sub": [string, variables]}
    return {"Fn::Sub": string}


def fnJoin(delimiter, values):
    joined = [delimiter, values]
    return {"Fn::Join": joined}
'''
LAMBDA = '''
LAMBDA_TRACING_CONFIG_DISABLED = "Disabled"
'''
XRAY = '''
from samtranslator.translator.arn_generator import ArnGenerator

ISOLATED = ["aws-iso", "aws-iso-b"]


def get_xray_managed_policy_name():
    partition_name = ArnGenerator.get_partition_name()
    if partition_name == "aws":
        return "Xray"
    if partition_name in ISOLATED:
        return "XrayIsolated"
    return "XrayDaemon"
'''
PULL = '''
class PullEventSource(ResourceMacro):
    def get_policy_arn(self):
        """The policy a subclass gives."""


class SQS(PullEventSource):
    resource_type = "SQS"

    def get_policy_arn(self):
        return ArnGenerator.generate_aws_managed_policy_arn("service-role/Queue")


class MQ(PullEventSource):
    resource_type = "MQ"

    def get_policy_arn(self):
        return None
'''
RULES = '''
from samtranslator.model.intrinsics import fnGetAtt, ref


class EventsRule(Resource):
    resource_type = "AWS::Events::Rule"
    runtime_attrs = {"rule_id": lambda self: ref(self.logical_id), "arn": lambda self: fnGetAtt(self.logical_id, "Arn")}
'''
EVENTS = '''
from samtranslator.model.events import EventsRule
from samtranslator.model.intrinsics import fnGetAtt, fnJoin, fnSub, ref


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

    @classmethod
    def generate_aws_managed_policy_arn(cls, policy_name):
        return f"arn:{ArnGenerator.get_partition_name()}:iam::aws:policy/{policy_name}"

    @classmethod
    def get_partition_name(cls, region=None):
        return "aws"


class PushEventSource(ResourceMacro):
    principal: str = None

    def _construct_permission(self, function, source_arn=None, source_account=None, suffix=""):
        lambda_permission = LambdaPermission("x" + suffix)
        lambda_permission.Action = "lambda:InvokeFunction"
        lambda_permission.FunctionName = function_name_or_arn
        lambda_permission.Principal = self.principal
        lambda_permission.SourceArn = source_arn
        lambda_permission.SourceAccount = source_account
        return lambda_permission


class Rule(PushEventSource):
    resource_type = "CloudWatchEvent"
    principal = "events.amazonaws.com"

    def to_cloudformation(self, function):
        rule = EventsRule(self.logical_id, attributes=function.get_passthrough_resource_attributes())
        source_arn = rule.get_runtime_attr("arn")
        return self._construct_permission(function, source_arn=source_arn)


class BusRule(Rule):
    resource_type = "EventBridgeRule"


class Topic(PushEventSource):
    resource_type = "SNS"
    principal = "sns.amazonaws.com"

    def to_cloudformation(self, **kwargs):
        function = kwargs.get("function")
        return [self._construct_permission(function, source_arn=self.Topic, suffix="Topic")]


class Bucket(PushEventSource):
    resource_type = "S3"
    principal = "s3.amazonaws.com"

    def to_cloudformation(self, **kwargs):
        source_account = ref("AWS::AccountId")
        return [self._construct_permission(kwargs["function"], source_account=source_account)]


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


def translator(policies: str = POLICIES, resources: str = RESOURCES, events: str = EVENTS, rules: str = RULES,
               intrinsics: str = INTRINSICS, xray: str = XRAY, pull: str = PULL) -> bytes:
    return archive(**{"aws_sam_translator-1.0.0/samtranslator/model/iam.py": policies,
                      "aws_sam_translator-1.0.0/samtranslator/model/lambda_.py": LAMBDA,
                      "aws_sam_translator-1.0.0/samtranslator/model/xray_utils.py": xray,
                      "aws_sam_translator-1.0.0/samtranslator/model/eventsources/pull.py": pull,
                      "aws_sam_translator-1.0.0/samtranslator/model/intrinsics.py": intrinsics,
                      "aws_sam_translator-1.0.0/samtranslator/model/events.py": rules,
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
        "dead_letter_queue_policy": {
            "PolicyName": "DeadLetterQueuePolicy", "Statement": [{"Action": "${action}", "Resource": "${resource}"}]},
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


def test_copies_who_each_event_lets_in_and_every_form_of_each_value_it_gives_the_permission():
    api = "arn:${AWS::Partition}:execute-api:${AWS::Region}:${AWS::AccountId}:${__ApiId__}/*"
    rule_arn = [{"Fn::GetAtt": ["${logical_id}", "Arn"]}]

    assert f.build(pypi(translator()))["eventPermissions"] == {
        "Api": {"Principal": "apigateway.amazonaws.com", "SourceArn": [api + "${path}", api + "/${method}${path}"],
                "SourceArnVariables": {"__ApiId__": "${api}"}},
        "CloudWatchEvent": {"Principal": "events.amazonaws.com", "SourceArn": rule_arn},
        "EventBridgeRule": {"Principal": "events.amazonaws.com", "SourceArn": rule_arn},
        "S3": {"Principal": "s3.amazonaws.com", "SourceAccount": [{"Ref": "AWS::AccountId"}]},
        "SNS": {"Principal": "sns.amazonaws.com", "SourceArn": ["${Topic}"]},
    }


def test_copies_each_table_a_class_gives_a_role_policy_an_argument_from():
    assert f.build(pypi(translator()))["policyArguments"] == {
        "dead_letter_queue_policy": {"action": {"SQS": "sqs:SendMessage", "SNS": "sns:Publish"}}}


def test_copies_each_managed_policy_a_role_is_given_and_what_decides_it():
    built = f.build(pypi(translator()))
    policy = "arn:${AWS::Partition}:iam::aws:policy/"
    traced = [{"Property": "Tracing"}, {"Property": "Tracing", "IsNot": "Disabled"}]

    assert built["managedPolicies"] == {"SamFunction._construct_role": [
        {"PolicyArn": policy + "service-role/Durable", "When": [{"Property": "DurableConfig"}]},
        {"PolicyArn": policy + "service-role/Basic", "When": [{"Property": "DurableConfig", "Not": True}]},
        {"PolicyArn": policy + "Xray", "When": traced + [{"Partition": ["aws"]}]},
        {"PolicyArn": policy + "XrayIsolated",
         "When": traced + [{"Partition": ["aws"], "Not": True}, {"Partition": ["aws-iso", "aws-iso-b"]}]},
        {"PolicyArn": policy + "XrayDaemon",
         "When": traced + [{"Partition": ["aws"], "Not": True}, {"Partition": ["aws-iso", "aws-iso-b"], "Not": True}]},
        {"PolicyArn": policy + "service-role/Vpc", "When": [{"Property": "VpcConfig"}]},
    ]}
    assert built["eventPolicies"] == {"SQS": [{"PolicyArn": policy + "service-role/Queue"}]}


@pytest.mark.parametrize("old, new, message", [
    ("if self.Tracing and tracing", "if self.Tracing or tracing", "is no test of a managed policy"),
    ("tracing != LAMBDA_TRACING_CONFIG_DISABLED", "tracing > LAMBDA_TRACING_CONFIG_DISABLED", "is no test this"),
    ("tracing != LAMBDA_TRACING_CONFIG_DISABLED", "tracing != DISABLED", "DISABLED is no constant"),
    ("tracing = intrinsics_resolver.resolve_parameter_refs(self.Tracing)", "tracing = self.Tracing",
     "is no test of a managed policy"),
    ("managed_policy_name = get_xray_managed_policy_name()", "managed_policy_name = name_of(self)",
     "is no policy name this script reads"),
    ('generate_aws_managed_policy_arn("service-role/Vpc")', 'generate_aws_managed_policy_arn(self.vpc_policy)',
     "is no policy name this script reads"),
    ("        if self.VpcConfig:\n            managed_policy_arns.append(",
     "        for _config in self.VpcConfig:\n            managed_policy_arns.append(",
     "attaches a managed policy under For"),
    ("        if self.VpcConfig:\n            managed_policy_arns.append(ArnGenerator.generate_aws_managed_policy_arn(",
     "        if self.VpcConfig:\n            managed_policy_arns.append(self.vpc and ArnGenerator."
     "generate_aws_managed_policy_arn(", "attaches a managed policy under BoolOp"),
])
def test_refuses_a_managed_policy_it_does_not_read(old, new, message):
    assert RESOURCES.count(old) == 1
    with pytest.raises(ValueError, match=message):
        f.build(pypi(translator(resources=RESOURCES.replace(old, new))))


@pytest.mark.parametrize("xray, events, message", [
    (XRAY.replace("    return \"XrayDaemon\"\n", ""), EVENTS, "chooses a policy name some way"),
    (XRAY.replace("if partition_name == \"aws\":", "if partition_name.startswith(\"aws\"):"), EVENTS,
     "is no test of a managed policy"),
    (XRAY, EVENTS.replace(":iam::aws:policy/{policy_name}", ":iam::aws:policy/{policy_name.lower()}"),
     r"writes \{policy_name.lower\(\)\} in an ARN"),
    (XRAY, EVENTS.replace('return f"arn:{ArnGenerator', 'return "arn:" + f"{ArnGenerator'),
     "makes an ARN some way this script does not read"),
])
def test_refuses_a_policy_name_or_a_managed_arn_it_does_not_read(xray, events, message):
    assert (xray, events) != (XRAY, EVENTS)
    with pytest.raises(ValueError, match=message):
        f.build(pypi(translator(xray=xray, events=events)))


def test_refuses_a_translator_attaching_no_managed_policy_to_an_event():
    with pytest.raises(ValueError, match="0 eventPolicies"):
        f.build(pypi(translator(pull=PULL.replace("ArnGenerator.generate_aws_managed_policy_arn", "policy_arn"))))


@pytest.mark.parametrize("old, new, message", [
    ("source_arn=self.Topic,", "source_arn=topic_of(self),", "is no value of a template this script reads"),
    ("source_arn=self.Topic,", "source_arn=arns[0],", "is no value of a template this script reads"),
    ("_construct_permission(function, source_arn=self.Topic", "_construct_permission(function, self.Topic",
     "gives its permission a value by position"),
    ("rule = EventsRule(self.logical_id, ", "rule = Rules(self.logical_id, ",
     "of a resource this script does not read"),
    ("        rule = EventsRule(", "        rule = other\n        rule = EventsRule(",
     "of a resource this script does not read"),
    ("        lambda_permission.SourceArn = source_arn\n        lambda_permission.SourceAccount = source_account\n", "",
     "_construct_permission assigns no parameter"),
])
def test_refuses_a_value_of_a_permission_it_does_not_read(old, new, message):
    assert EVENTS.count(old) == 1
    with pytest.raises(ValueError, match=message):
        f.build(pypi(translator(events=EVENTS.replace(old, new))))


@pytest.mark.parametrize("rules, intrinsics, message", [
    (RULES.replace('"arn": lambda self: fnGetAtt', '"arn": lambda rule: fnGetAtt'), INTRINSICS,
     "gives its arn some way this script does not read"),
    (RULES.replace('fnGetAtt(self.logical_id, "Arn")', 'fnGetAtt(self.name, "Arn")'), INTRINSICS,
     "gives its arn of its name"),
    (RULES.replace('"arn": lambda', '"name": lambda'), INTRINSICS, "gives its arn some way this script does not read"),
    (RULES, INTRINSICS.replace('    return {"Fn::GetAtt"', '    print(logical_name)\n    return {"Fn::GetAtt"'),
     "does more than return a value of its parameters"),
    (RULES, INTRINSICS.replace("def fnGetAtt(logical_name, attribute_name):",
                               "def fnGetAtt(logical_name, other, attribute_name):"),
     "is called without its attribute_name"),
])
def test_refuses_a_resource_or_a_function_it_does_not_read(rules, intrinsics, message):
    with pytest.raises(ValueError, match=message):
        f.build(pypi(translator(rules=rules, intrinsics=intrinsics)))


def test_refuses_two_tables_giving_a_policy_one_argument():
    resources = RESOURCES + '''

class OtherFunction:
    dead_letter_queue_policy_actions = {"SQS": "sqs:SendMessageBatch"}

    def _construct_role(self):
        return IAMRolePolicies().dead_letter_queue_policy(self.dead_letter_queue_policy_actions["SQS"], self.target)
'''
    with pytest.raises(ValueError, match="two tables give dead_letter_queue_policy its action"):
        f.build(pypi(translator(resources=resources)))


@pytest.mark.parametrize("old, new, message", [
    ('    principal = "events.amazonaws.com"\n', "", "the event Rule gives no principal or type"),
    ('"EventBridgeRule"', '"CloudWatchEvent"', "two classes give the permission of an event of type CloudWatchEvent"),
    ("{method}{path}", "{method.upper()}{path}", "is no text this script reads"),
    ("resource=resource),", "resource=resource, region=region),", "makes a source ARN by"),
    ("resource=resource),", "resource=other),", "of a resource this script does not read"),
    ("return arn.format(partition, service, resource, region=region)", "return arn", "makes an ARN some way"),
    ("class ArnGenerator", "class Arns", "0 ArnGenerator.generate_arn, not one"),
    ("class SQSQueuePolicies", "class Queues", "0 queuePolicies"),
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
    with pytest.raises(ValueError, match="0 rolePolicies"):
        f.build(pypi(translator(policies="", resources=RESOURCES.replace("IAMRolePolicies.", "Policies."))))
    with pytest.raises(ValueError, match="0 policyArguments"):
        f.build(pypi(translator(resources=RESOURCES.replace("self.dead_letter_queue_policy_actions[", "table["))))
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
