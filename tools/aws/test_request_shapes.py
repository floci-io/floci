"""Tests for request_shapes, the generator behind regen_dynamodb_shapes, regen_sesv2_shapes, regen_apigateway_shapes,
regen_ecs_shapes, regen_eks_shapes, regen_codebuild_shapes, regen_ssm_shapes, regen_secretsmanager_shapes,
regen_memorydb_shapes, regen_organizations_shapes and regen_emr_serverless_shapes, and of the constraints
regen_resource_groups_shapes, regen_ecr_shapes, regen_iam_shapes and regen_sts_shapes vendor.

Each generator names a model, an output and, for the constraints flavour, its operations, and hands
the rest here, so what any one of them does differently is a constant and what they all do is
tested once.

Run with: pytest tools/aws -q  (or: make aws-data-test)
"""
from __future__ import annotations

import gzip
import json
import re
from copy import deepcopy
from pathlib import Path

import pytest

import regen_accessanalyzer_shapes
import regen_account_shapes
import regen_acm_shapes
import regen_amp_shapes
import regen_amplify_shapes
import regen_amplifybackend_shapes
import regen_amplifygen3_shapes
import regen_amplifyuibuilder_shapes
import regen_apigateway_documentation_shapes
import regen_apigateway_shapes
import regen_apigateway_stage_shapes
import regen_appconfig_shapes
import regen_appintegrations_shapes
import regen_athena_shapes
import regen_autoscaling_shapes
import regen_bcm_data_exports_shapes
import regen_bcm_pricing_calculator_shapes
import regen_bedrock_runtime_shapes
import regen_bedrock_shapes
import regen_ce_shapes
import regen_cloudcontrol_shapes
import regen_codeartifact_shapes
import regen_codebuild_constraint_shapes
import regen_cognito_identity_shapes
import regen_cognito_shapes
import regen_control_catalog_shapes
import regen_cur_shapes
import regen_detective_shapes
import regen_dynamodb_shapes
import regen_dynamodbstreams_shapes
import regen_ecr_shapes
import regen_ecs_shapes
import regen_eks_shapes
import regen_backup_shapes
import regen_codebuild_shapes
import regen_elasticbeanstalk_shapes
import regen_globalaccelerator_shapes
import regen_kinesisanalytics_shapes
import regen_marketplace_discovery_shapes
import regen_memorydb_shapes
import regen_mwaa_shapes
import regen_rum_shapes
import regen_sagemaker_endpoint_config_shapes
import regen_sagemaker_training_job_shapes
import regen_sagemaker_processing_job_shapes
import regen_sagemaker_transform_job_shapes
import regen_sagemaker_runtime_shapes
import regen_secretsmanager_shapes
import regen_servicequotas_shapes
import regen_ssm_shapes
import regen_sqs_shapes
import regen_emr_containers_shapes
import regen_eventbridgev2_shapes
import regen_emr_serverless_shapes
import regen_iam_shapes
import regen_identitystore_shapes
import regen_cloudfront_keyvaluestore_shapes
import regen_cloudmap_shapes
import regen_cloudwatch_shapes
import regen_config_shapes
import regen_elasticsearch_shapes
import regen_kinesis_shapes
import regen_kinesisvideo_shapes
import regen_kms_shapes
import regen_lambda_event_source_mapping_shapes
import regen_lambda_microvm_shapes
import regen_opensearch_shapes
import regen_organizations_shapes
import regen_payment_cryptography_data_shapes
import regen_payment_cryptography_shapes
import regen_pricing_shapes
import regen_logs_delivery_shapes
import regen_resource_groups_shapes
import regen_rekognition_shapes
import regen_s3vectors_shapes
import regen_scheduler_shapes
import regen_securityhub_shapes
import regen_sesv2_multi_region_endpoint_shapes
import regen_sesv2_shapes
import regen_stepfunctions_shapes
import regen_sts_shapes
import regen_tagging_shapes
import regen_route53_shapes
import regen_textract_shapes
import regen_transcribe_shapes
import regen_wafv2_api_key_shapes
import regen_wafv2_shapes
import regen_marketplace_reporting_shapes
import regen_opensearch_shapes
import regen_translate_shapes
import regen_xray_shapes
import request_shapes as r


DYNAMODB_MODEL = {
    "operations": {
        "Scan": {"input": {"shape": "ScanInput"}, "output": {"shape": "ScanOutput"}},
        "DescribeLimits": {"input": {"shape": "DescribeLimitsInput"}},
        "NoInput": {},
    },
    "shapes": {
        "ScanInput": {"type": "structure", "required": ["TableName"], "members": {
            "TableName": {"shape": "TableName"},
            "AttributesToGet": {"shape": "AttributeNameList"},
            "ExclusiveStartKey": {"shape": "Key"},
        }},
        "ScanOutput": {"type": "structure", "members": {"Count": {"shape": "Integer"}}},
        "DescribeLimitsInput": {"type": "structure", "members": {}},
        "TableName": {"type": "string", "min": 3},
        "AttributeNameList": {"type": "list", "member": {"shape": "AttributeName"}},
        "AttributeName": {"type": "string"},
        "Key": {"type": "map", "key": {"shape": "AttributeName"}, "value": {"shape": "AttributeValue"}},
        "AttributeValue": {"type": "structure", "members": {"S": {"shape": "AttributeName"}}},
        "Integer": {"type": "integer"},
    },
}


SESV2_MODEL = {
    "operations": {
        "SendEmail": {"input": {"shape": "SendEmailRequest"}, "output": {"shape": "SendEmailResponse"}},
        "GetEmailIdentity": {"input": {"shape": "GetEmailIdentityRequest"}},
        "NoInput": {},
    },
    "shapes": {
        "SendEmailRequest": {"type": "structure", "members": {
            "FromEmailAddress": {"shape": "EmailAddress"},
            "ReplyToAddresses": {"shape": "EmailAddressList"},
            "Content": {"shape": "EmailContent"},
        }},
        "SendEmailResponse": {"type": "structure", "members": {"MessageId": {"shape": "OutboundMessageId"}}},
        "GetEmailIdentityRequest": {"type": "structure", "members": {
            "EmailIdentity": {"shape": "Identity", "location": "uri", "locationName": "EmailIdentity"},
            "NextToken": {"shape": "NextToken", "location": "querystring", "locationName": "NextToken"},
        }},
        "EmailAddress": {"type": "string"},
        "EmailAddressList": {"type": "list", "member": {"shape": "EmailAddress"}},
        "EmailContent": {"type": "structure", "members": {"Raw": {"shape": "RawMessage"}}},
        "RawMessage": {"type": "structure", "members": {"Data": {"shape": "RawMessageData"}}},
        "RawMessageData": {"type": "blob"},
        "OutboundMessageId": {"type": "string"},
        "Identity": {"type": "string", "min": 1},
        "NextToken": {"type": "string"},
    },
}


def test_keeps_only_input_shapes_and_their_types():
    doc = r.build(DYNAMODB_MODEL, "botocore test", "tools/aws/regen_dynamodb_shapes.py")

    assert doc["_source"] == {"generator": "tools/aws/regen_dynamodb_shapes.py", "botocore": "botocore test"}
    assert doc["operations"] == {"DescribeLimits": "DescribeLimitsInput", "Scan": "ScanInput"}
    assert "ScanOutput" not in doc["shapes"]
    assert "Integer" not in doc["shapes"]
    assert doc["shapes"]["ScanInput"] == {"type": "structure", "members": {
        "TableName": "TableName", "AttributesToGet": "AttributeNameList", "ExclusiveStartKey": "Key"}}
    assert doc["shapes"]["TableName"] == {"type": "string"}
    assert doc["shapes"]["AttributeNameList"] == {"type": "list", "member": "AttributeName"}
    assert doc["shapes"]["Key"] == {"type": "map", "value": "AttributeValue"}


def test_keeps_required_members_only_when_asked():
    doc = r.build(DYNAMODB_MODEL, "botocore test", "tools/aws/regen_dynamodb_shapes.py", required=True)

    assert doc["shapes"]["ScanInput"]["required"] == ["TableName"]
    assert "required" not in doc["shapes"]["DescribeLimitsInput"]


def test_keeps_only_body_members_of_input_shapes():
    doc = r.build(SESV2_MODEL, "botocore test", "tools/aws/regen_sesv2_shapes.py")

    assert doc["_source"] == {"generator": "tools/aws/regen_sesv2_shapes.py", "botocore": "botocore test"}
    assert doc["operations"] == {"GetEmailIdentity": "GetEmailIdentityRequest", "SendEmail": "SendEmailRequest"}
    assert "SendEmailResponse" not in doc["shapes"]
    assert "OutboundMessageId" not in doc["shapes"]
    assert doc["shapes"]["SendEmailRequest"] == {"type": "structure", "members": {
        "FromEmailAddress": "EmailAddress", "ReplyToAddresses": "EmailAddressList", "Content": "EmailContent"}}
    assert doc["shapes"]["EmailAddressList"] == {"type": "list", "member": "EmailAddress"}
    assert doc["shapes"]["RawMessageData"] == {"type": "blob"}


def test_only_member_keeps_one_member_of_the_operation_and_requires_none():
    model = {"operations": {"Create": {"input": {"shape": "CreateInput"}}, "Update": {"input": {"shape": "UpdateInput"}}},
             "shapes": {"CreateInput": {"required": ["Name"],
                                        "members": {"Name": {"shape": "Name"}, "Settings": {"shape": "Settings"}}},
                        "UpdateInput": {"required": ["Name"], "members": {"Name": {"shape": "Name"}}}}}

    shapes = r.only_member("Create", "Settings")(model)["shapes"]

    assert shapes["CreateInput"] == {"required": [], "members": {"Settings": {"shape": "Settings"}}}
    assert shapes["UpdateInput"] == {"required": ["Name"], "members": {"Name": {"shape": "Name"}}}


def test_drops_uri_and_query_members():
    doc = r.build(SESV2_MODEL, "botocore test", "tools/aws/regen_sesv2_shapes.py")

    assert doc["shapes"]["GetEmailIdentityRequest"] == {"type": "structure", "members": {}}
    assert "Identity" not in doc["shapes"]
    assert "NextToken" not in doc["shapes"]


def test_keeps_output_shapes_when_asked():
    doc = r.build(SESV2_MODEL, "botocore test", "tools/aws/regen_emr_serverless_shapes.py", outputs=True)

    assert doc["operations"] == {"GetEmailIdentity": "GetEmailIdentityRequest", "SendEmail": "SendEmailRequest"}
    assert doc["shapes"]["SendEmailResponse"] == {"type": "structure", "members": {"MessageId": "OutboundMessageId"}}
    assert doc["shapes"]["OutboundMessageId"] == {"type": "string"}
    assert doc["shapes"]["GetEmailIdentityRequest"] == {"type": "structure", "members": {}}


def test_emr_serverless_shapes_keep_the_output_shapes(monkeypatch):
    calls = []
    monkeypatch.setattr(r, "main", lambda argv, **kwargs: calls.append((argv, kwargs)) or 0)

    assert regen_emr_serverless_shapes.main(["--check"]) == 0
    assert calls == [(["--check"], {
        "script": regen_emr_serverless_shapes.__file__,
        "model": Path("emr-serverless/2021-07-13"),
        "output": r.REPO_ROOT / "src/main/resources/aws/emr-serverless-shapes.json",
        "description": regen_emr_serverless_shapes.__doc__,
        "outputs": True,
    })]


def _main(output: Path) -> int:
    return r.main(["--check", "--output", str(output)], script=r.__file__, model=Path("svc/service-2.json"),
                  output=output, description="test")


def test_check_ignores_provenance(tmp_path, monkeypatch):
    output = tmp_path / "shapes.json"
    output.write_text(r.render(r.build(DYNAMODB_MODEL, "botocore 0.0.1 (local/aws/botocore)",
                                       "tools/aws/regen_test_shapes.py")), encoding="utf-8")
    monkeypatch.setattr(r, "resolve_botocore_data", lambda explicit: (tmp_path, "--botocore-data /elsewhere"))
    monkeypatch.setattr(r, "load_model", lambda data, model: DYNAMODB_MODEL)

    assert _main(output) == 0


def test_check_reports_changed_shapes(tmp_path, monkeypatch):
    output = tmp_path / "shapes.json"
    changed = {**DYNAMODB_MODEL, "shapes": {**DYNAMODB_MODEL["shapes"], "TableName": {"type": "integer"}}}
    output.write_text(r.render(r.build(changed, "botocore test", "tools/aws/regen_test_shapes.py")),
                      encoding="utf-8")
    monkeypatch.setattr(r, "resolve_botocore_data", lambda explicit: (tmp_path, "botocore test"))
    monkeypatch.setattr(r, "load_model", lambda data, model: DYNAMODB_MODEL)

    assert _main(output) == 1


def test_main_adds_the_generators_own_reading_of_the_model_and_checks_against_it(tmp_path, monkeypatch):
    output = tmp_path / "shapes.json"
    monkeypatch.setattr(r, "resolve_botocore_data", lambda explicit: (tmp_path, "botocore test"))
    monkeypatch.setattr(r, "load_model", lambda data, model: DYNAMODB_MODEL)

    def operation_count(model: dict, document: dict) -> None:
        document["operationCount"] = len(model["operations"])

    def run(*argv: str) -> int:
        return r.main([*argv, "--output", str(output)], script=r.__file__, model=Path("svc/service-2.json"),
                      output=output, description="test", extend=operation_count)

    assert run() == 0
    assert json.loads(output.read_text(encoding="utf-8"))["operationCount"] == 3
    assert run("--check") == 0
    # A file without the reading is stale.
    output.write_text(r.render(r.build(DYNAMODB_MODEL, "botocore test", "tools/aws/regen_test_shapes.py")),
                      encoding="utf-8")
    assert run("--check") == 1


def test_output_is_stable():
    first = r.render(r.build(DYNAMODB_MODEL, "botocore test", "tools/aws/regen_dynamodb_shapes.py"))
    second = r.render(r.build(DYNAMODB_MODEL, "botocore test", "tools/aws/regen_dynamodb_shapes.py"))

    assert first == second
    assert first.endswith("\n")


def test_generator_name_is_the_scripts_path_from_the_repository_root():
    assert r.generator_name(regen_dynamodb_shapes.__file__) == "tools/aws/regen_dynamodb_shapes.py"
    assert r.generator_name(regen_sesv2_shapes.__file__) == "tools/aws/regen_sesv2_shapes.py"
    assert r.generator_name(regen_apigateway_shapes.__file__) == "tools/aws/regen_apigateway_shapes.py"
    assert r.generator_name(regen_ecs_shapes.__file__) == "tools/aws/regen_ecs_shapes.py"
    assert r.generator_name(regen_organizations_shapes.__file__) == "tools/aws/regen_organizations_shapes.py"


def test_generator_name_outside_the_repository_is_the_file_name(tmp_path):
    assert r.generator_name(str(tmp_path / "regen_copy_shapes.py")) == "regen_copy_shapes.py"


def test_load_model_reads_a_gzipped_service_model(tmp_path):
    version = tmp_path / "svc" / "2020-01-01"
    version.mkdir(parents=True)
    with gzip.open(version / "service-2.json.gz", "wt", encoding="utf-8") as f:
        json.dump(SESV2_MODEL, f)

    assert r.load_model(tmp_path, Path("svc/2020-01-01")) == SESV2_MODEL


@pytest.mark.parametrize("name, opened", [("examples-1.json", open), ("examples-1.json.gz", gzip.open)])
def test_main_gives_the_generator_the_examples_plain_or_gzipped(tmp_path, monkeypatch, name, opened):
    printed = {"GetKeyPolicy": [{"output": {"Policy": "{}"}}]}
    with opened(tmp_path / name, "wt", encoding="utf-8") as f:
        json.dump({"version": "1.0", "examples": printed}, f)
    monkeypatch.setattr(r, "resolve_botocore_data", lambda _: (tmp_path, "botocore test"))
    monkeypatch.setattr(r, "load_model", lambda data, model: DYNAMODB_MODEL)
    seen = []

    assert r.main(["--output", str(tmp_path / "out.json")], script=r.__file__, model=Path("."), output=tmp_path,
                  examples=True, extend=lambda model, document: seen.append(model["examples"])) == 0
    assert seen == [printed]


def test_main_without_the_examples_it_needs_exits(tmp_path, monkeypatch):
    monkeypatch.setattr(r, "resolve_botocore_data", lambda _: (tmp_path, "botocore test"))
    monkeypatch.setattr(r, "load_model", lambda data, model: DYNAMODB_MODEL)

    with pytest.raises(SystemExit, match="no examples-1.json"):
        r.main(["--output", str(tmp_path / "out.json")], script=r.__file__, model=Path("."), output=tmp_path,
               examples=True)


def test_the_output_bounds_are_each_operation_s_top_level_output_members_declaring_one():
    model = {"operations": {"Get": {"input": {"shape": "GetRequest"}, "output": {"shape": "GetResponse"}},
                            "Put": {"input": {"shape": "GetRequest"}}},
             "shapes": {"GetRequest": {"type": "structure", "members": {}},
                        "GetResponse": {"type": "structure", "members": {
                            "Content": {"shape": "content"}, "Name": {"shape": "name"}, "Items": {"shape": "items"}}},
                        "content": {"type": "string", "min": 0, "max": 10000}, "name": {"type": "string"},
                        "items": {"type": "list", "member": {"shape": "name"}, "max": 5}}}
    document = {}

    r.output_bounds(model, document)

    assert document == {"outputBounds": {"Get": {"Content": {"min": 0, "max": 10000}, "Items": {"max": 5}}}}


def test_load_model_without_a_service_model_exits(tmp_path):
    with pytest.raises(SystemExit):
        r.load_model(tmp_path, Path("svc/2020-01-01"))


@pytest.mark.parametrize("script, model, output, options", [
    (regen_dynamodb_shapes, "dynamodb/2012-08-10", "dynamodb-request-shapes.json", {"required": True}),
    (regen_dynamodbstreams_shapes, "dynamodbstreams/2012-08-10", "dynamodbstreams-request-shapes.json",
     {"constraints": True, "prepare": regen_dynamodbstreams_shapes.prepare}),
    (regen_sesv2_shapes, "sesv2/2019-09-27", "sesv2-request-shapes.json", {}),
    (regen_apigateway_shapes, "apigateway/2015-07-09", "apigateway-request-shapes.json", {}),
    (regen_ecs_shapes, "ecs/2014-11-13", "ecs-request-shapes.json", {}),
    (regen_eks_shapes, "eks/2017-11-01", "eks-request-shapes.json", {}),
    (regen_backup_shapes, "backup/2018-11-15", "backup-request-shapes.json", {}),
    (regen_codebuild_shapes, "codebuild/2016-10-06", "codebuild-request-shapes.json", {}),
    (regen_ssm_shapes, "ssm/2014-11-06", "ssm-request-shapes.json",
     {"extend": regen_ssm_shapes.readings}),
    (regen_secretsmanager_shapes, "secretsmanager/2017-10-17", "secretsmanager-request-shapes.json", {}),
    (regen_memorydb_shapes, "memorydb/2021-01-01", "memorydb-request-shapes.json", {}),
    (regen_sqs_shapes, "sqs/2012-11-05", "sqs-request-shapes.json", {}),
    (regen_organizations_shapes, "organizations/2016-11-28", "organizations-request-shapes.json",
     {"extend": regen_organizations_shapes.enums}),
    (regen_iam_shapes, "iam/2010-05-08", "iam-request-shapes.json",
     {"constraints": True, "prepare": regen_iam_shapes.prepare, "extend": regen_iam_shapes.readings}),
    (regen_sts_shapes, "sts/2011-06-15", "sts-request-shapes.json",
     {"constraints": True, "prepare": regen_sts_shapes.prepare, "extend": regen_sts_shapes.readings}),
    (regen_kms_shapes, "kms/2014-11-01", "kms-request-shapes.json",
     {"required": True, "extend": regen_kms_shapes.readings, "examples": True}),
])
def test_each_script_runs_the_shared_main_with_its_model_and_output(script, model, output, options, monkeypatch):
    calls = []
    monkeypatch.setattr(r, "main", lambda argv, **kwargs: calls.append((argv, kwargs)) or 0)

    assert script.main(["--check"]) == 0
    assert calls == [(["--check"], {
        "script": script.__file__,
        "model": Path(model),
        "output": r.REPO_ROOT / "src/main/resources/aws" / output,
        "description": script.__doc__,
        **options,
    })]


def test_a_sessions_tags_hold_the_member_documented_as_the_thing_the_guide_names_and_a_policy_variable():
    vendored = {"tags": [{"tag": "aws:x:by", "policyVariable": "aws:userid"},
                         {"tag": "aws:x:on", "idOf": "managed node"}],
                "characters": ["Unicode letters", "0-9", "space", "-", "\\", "]", "@"]}
    model = {"operations": {"StartSession": {"input": {"shape": "StartSessionRequest"}}}, "shapes": {
        "StartSessionRequest": {"type": "structure", "members": {"Target": {"shape": "S"}, "Reason": {"shape": "S"}}},
        "Session": {"type": "structure", "members": {
            "Target": {"shape": "S", "documentation": "<p>The managed node that the session connected to.</p>"},
            "Reason": {"shape": "S", "documentation": "<p>The reason.</p>"},
            # Not what a request starting a session gives.
            "Details": {"shape": "S", "documentation": "<p>What the managed node answered.</p>"}}}}}
    document = {}
    regen_ssm_shapes.session_tags(model, document, vendored)
    assert document == {"sessionTags": {"idPattern": r"[\p{L}0-9 \-\\\]@]*", "tags": {
        "aws:x:by": {"policyVariable": "aws:userid"}, "aws:x:on": {"member": "Target"}}}}

    model["shapes"]["Session"]["members"]["Reason"]["documentation"] = "<p>Why the managed node is used.</p>"
    with pytest.raises(ValueError, match="as the managed node aws:x:on holds the ID of"):
        regen_ssm_shapes.session_tags(model, {}, vendored)
    with pytest.raises(ValueError, match="'any digit', which name no one character"):
        regen_ssm_shapes.character_pattern(["any digit"])


CONSTRAINED_MODEL = {
    "operations": {
        "Put": {"input": {"shape": "PutRequest"}, "output": {"shape": "PutResponse"}},
        "Unused": {"input": {"shape": "UnusedRequest"}},
    },
    "shapes": {
        "PutRequest": {"type": "structure", "required": ["name"], "members": {
            "name": {"shape": "Name", "documentation": "dropped"},
            "rules": {"shape": "RuleList"},
            "tags": {"shape": "TagMap"},
            "id": {"shape": "Name", "location": "uri", "locationName": "Id"},
        }},
        "PutResponse": {"type": "structure", "members": {}},
        "UnusedRequest": {"type": "structure", "members": {"other": {"shape": "Other"}}},
        "Name": {"type": "string", "min": 1, "max": 5, "pattern": "[a-z]+", "documentation": "dropped"},
        "RuleList": {"type": "list", "min": 0, "max": 25, "member": {"shape": "Kind"}},
        "Kind": {"type": "string", "enum": ["A", "B"]},
        "TagMap": {"type": "map", "key": {"shape": "Name"}, "value": {"shape": "Kind"}},
        "Other": {"type": "string"},
    },
}


@pytest.mark.parametrize("script, model_path", [
    (regen_athena_shapes, "athena/2017-05-18"),
    (regen_amp_shapes, "amp/2020-08-01"),
    (regen_config_shapes, "config/2014-11-12"),
    (regen_kinesis_shapes, "kinesis/2013-12-02"),
    (regen_rekognition_shapes, "rekognition/2016-06-27"),
])
def test_generators_keep_constraints_for_every_operation_and_detect_new_operations(script, model_path, tmp_path, monkeypatch):
    output = tmp_path / "request-shapes.json"
    model = deepcopy(CONSTRAINED_MODEL)
    model["shapes"]["Image"] = {"type": "structure", "members": {"Bytes": {"shape": "Blob"}}}
    model["shapes"]["Blob"] = {"type": "blob"}
    monkeypatch.setattr(r, "resolve_botocore_data", lambda explicit: (tmp_path, "botocore test"))
    monkeypatch.setattr(r, "load_model", lambda data, model_path: deepcopy(model))
    args = ["--output", str(output)]

    assert script.MODEL == Path(model_path)
    assert script.main(args) == 0
    doc = json.loads(output.read_text())
    assert doc["operations"] == {"Put": "PutRequest", "Unused": "UnusedRequest"}
    assert doc["shapes"]["Name"]["min"] == 1
    assert doc["shapes"]["Name"]["pattern"] == "[a-z]+"
    assert doc["shapes"]["PutRequest"]["required"] == ["name"]
    assert doc["shapes"]["Kind"]["enum"] == ["A", "B"]
    assert doc["shapes"]["RuleList"]["max"] == 25
    assert doc["shapes"]["TagMap"]["key"] == "Name"
    assert script.main(["--check", *args]) == 0

    changed = {**model, "operations": {**model["operations"],
                                                "NewOperation": {"input": {"shape": "PutRequest"}}}}
    monkeypatch.setattr(r, "load_model", lambda data, model_path: deepcopy(changed))
    assert script.main(["--check", *args]) == 1
    assert script.main(args) == 0
    assert "NewOperation" in json.loads(output.read_text())["operations"]


def test_build_constraints_keeps_the_named_operations_with_their_constraints():
    doc = r.build_constraints(CONSTRAINED_MODEL, ("Put",), "botocore test", "tools/aws/regen_x_shapes.py")

    assert doc["_source"] == {"generator": "tools/aws/regen_x_shapes.py", "botocore": "botocore test"}
    assert doc["operations"] == {"Put": "PutRequest"}
    assert set(doc["shapes"]) == {"PutRequest", "Name", "RuleList", "Kind", "TagMap"}
    # Members bound elsewhere than the body stay: the JSON protocols send every member in the body.
    assert doc["shapes"]["PutRequest"] == {"type": "structure", "required": ["name"], "members": {
        "name": "Name", "rules": "RuleList", "tags": "TagMap", "id": "Name"}}
    assert doc["shapes"]["Name"] == {"type": "string", "min": 1, "max": 5, "pattern": "[a-z]+"}
    assert doc["shapes"]["RuleList"] == {"type": "list", "min": 0, "max": 25, "member": "Kind"}
    assert doc["shapes"]["Kind"] == {"type": "string", "enum": ["A", "B"]}
    assert doc["shapes"]["TagMap"] == {"type": "map", "key": "Name", "value": "Kind"}


def test_build_constraints_keeps_the_sensitive_mark_only_when_asked():
    model = deepcopy(CONSTRAINED_MODEL)
    model["shapes"]["Name"]["sensitive"] = True

    asked = r.build_constraints(model, ("Put",), "botocore test", "tools/aws/regen_x_shapes.py", sensitive=True)
    default = r.build_constraints(model, ("Put",), "botocore test", "tools/aws/regen_x_shapes.py")

    assert asked["shapes"]["Name"] == {"type": "string", "min": 1, "max": 5, "pattern": "[a-z]+", "sensitive": True}
    assert "sensitive" not in default["shapes"]["Name"]
    assert "sensitive" not in asked["shapes"]["Kind"]


def test_build_constraints_keeps_the_union_mark_only_when_asked():
    model = deepcopy(CONSTRAINED_MODEL)
    model["shapes"]["PutRequest"]["union"] = True

    asked = r.build_constraints(model, ("Put",), "botocore test", "tools/aws/regen_x_shapes.py", union=True)
    default = r.build_constraints(model, ("Put",), "botocore test", "tools/aws/regen_x_shapes.py")

    assert asked["shapes"]["PutRequest"]["union"] is True
    assert "union" not in default["shapes"]["PutRequest"]
    assert "union" not in asked["shapes"]["Name"]


def test_build_constraints_names_the_query_string_members_only_when_asked():
    model = deepcopy(CONSTRAINED_MODEL)
    model["shapes"]["PutRequest"]["members"]["kind"] = {"shape": "Kind", "location": "querystring"}

    asked = r.build_constraints(model, ("Put", "Unused"), "botocore test", "tools/aws/regen_x_shapes.py", query=True)
    default = r.build_constraints(model, ("Put", "Unused"), "botocore test", "tools/aws/regen_x_shapes.py")

    # The URI member and the body members stay out, and so does an operation with no query string member.
    assert asked["query"] == {"Put": ["kind"]}
    assert asked["shapes"] == default["shapes"]
    assert "query" not in default


def test_build_constraints_refuses_a_query_string_member_sent_under_another_name():
    model = deepcopy(CONSTRAINED_MODEL)
    model["shapes"]["PutRequest"]["members"]["kind"] = {"shape": "Kind", "location": "querystring",
                                                        "locationName": "k"}

    with pytest.raises(ValueError, match="kind"):
        r.build_constraints(model, ("Put",), "botocore test", "tools/aws/regen_x_shapes.py", query=True)


def test_build_constraints_refuses_an_operation_the_model_does_not_name():
    # A misspelled name in a generator's OPERATIONS fails the generation rather than vendoring a
    # file quietly missing that operation, which --check would then call up to date.
    with pytest.raises(KeyError):
        r.build_constraints(CONSTRAINED_MODEL, ("Puut",), "botocore test", "tools/aws/regen_x_shapes.py")


def _constraints_main(output: Path, *argv: str, **extra) -> int:
    return r.main(list(argv) or ["--check", "--output", str(output)], script=r.__file__,
                  model=Path("svc/service-2.json"), output=output, description="test",
                  operations=("Put",), **extra)


def test_constraints_check_ignores_provenance(tmp_path, monkeypatch):
    output = tmp_path / "shapes.json"
    output.write_text(r.render(r.build_constraints(CONSTRAINED_MODEL, ("Put",),
                                                   "botocore 0.0.1 (local/aws/botocore)",
                                                   "tools/aws/regen_x_shapes.py")), encoding="utf-8")
    monkeypatch.setattr(r, "resolve_botocore_data", lambda explicit: (tmp_path, "--botocore-data /elsewhere"))
    monkeypatch.setattr(r, "load_model", lambda data, model: CONSTRAINED_MODEL)

    assert _constraints_main(output) == 0


def test_constraints_check_reports_a_changed_constraint(tmp_path, monkeypatch):
    output = tmp_path / "shapes.json"
    changed = {**CONSTRAINED_MODEL,
               "shapes": {**CONSTRAINED_MODEL["shapes"], "Name": {"type": "string", "min": 1, "max": 9}}}
    output.write_text(r.render(r.build_constraints(changed, ("Put",), "botocore test",
                                                   "tools/aws/regen_x_shapes.py")), encoding="utf-8")
    monkeypatch.setattr(r, "resolve_botocore_data", lambda explicit: (tmp_path, "botocore test"))
    monkeypatch.setattr(r, "load_model", lambda data, model: CONSTRAINED_MODEL)

    assert _constraints_main(output) == 1


def test_main_builds_from_the_prepared_model_and_checks_against_it(tmp_path, monkeypatch):
    # The one thing a generator may do to the model before the build, which IAM hands the driver to
    # vendor a request without the members it answers for itself. Dropping the callback, or running it
    # after the build, would vendor the model as loaded, so the file is read both ways here: it
    # carries what `prepare` left, and the staleness check calls that file up to date only when it
    # prepares the model the same way.
    output = tmp_path / "shapes.json"
    monkeypatch.setattr(r, "resolve_botocore_data", lambda explicit: (tmp_path, "botocore test"))
    monkeypatch.setattr(r, "load_model", lambda data, model: CONSTRAINED_MODEL)
    reduced = {**CONSTRAINED_MODEL, "shapes": {
        **CONSTRAINED_MODEL["shapes"],
        "PutRequest": {"type": "structure", "members": {"rules": {"shape": "RuleList"}}}}}

    assert _constraints_main(output, "--output", str(output), prepare=lambda model: reduced) == 0

    doc = json.loads(output.read_text(encoding="utf-8"))
    assert doc["shapes"]["PutRequest"] == {"type": "structure", "members": {"rules": "RuleList"}}
    # The members the reduction dropped take their shapes with them.
    assert "Name" not in doc["shapes"]
    assert _constraints_main(output, "--check", "--output", str(output),
                             prepare=lambda model: reduced) == 0
    assert _constraints_main(output, "--check", "--output", str(output)) == 1


def test_build_constraints_output_is_stable():
    first = r.render(r.build_constraints(CONSTRAINED_MODEL, ("Put",), "botocore test", "tools/aws/regen_x_shapes.py"))
    second = r.render(r.build_constraints(CONSTRAINED_MODEL, ("Put",), "botocore test", "tools/aws/regen_x_shapes.py"))

    assert first == second
    assert first.endswith("\n")


@pytest.mark.parametrize("script, model, output, extra", [
    (regen_apigateway_documentation_shapes, "apigateway/2015-07-09",
     "apigateway-documentation-request-shapes.json", {}),
    (regen_apigateway_stage_shapes, "apigateway/2015-07-09", "apigateway-stage-request-shapes.json", {}),
    # IAM vendors some operations in part, so it hands the driver its reductions as well as the
    # list: the required members an operation answers for itself and the members it answers in a
    # wording of its own.
    (regen_account_shapes, "account/2021-02-01", "account-request-shapes.json", {}),
    (regen_acm_shapes, "acm/2015-12-08", "acm-request-shapes.json", {"prepare": regen_acm_shapes.prepare}),
    (regen_bcm_data_exports_shapes, "bcm-data-exports/2023-11-26", "bcm-data-exports-request-shapes.json", {}),
    (regen_translate_shapes, "translate/2017-07-01", "translate-request-shapes.json",
     {"prepare": r.drop_blob_and_timestamp_members}),
    (regen_transcribe_shapes, "transcribe/2017-10-26", "transcribe-request-shapes.json", {}),
    (regen_identitystore_shapes, "identitystore/2020-06-15", "identitystore-request-shapes.json", {}),
    (regen_cognito_shapes, "cognito-idp/2016-04-18", "cognito-request-shapes.json",
     {"prepare": regen_cognito_shapes.prepare, "sensitive": True}),
    (regen_cognito_identity_shapes, "cognito-identity/2014-06-30", "cognito-identity-request-shapes.json", {}),
    (regen_appconfig_shapes, "appconfig/2019-10-09", "appconfig-request-shapes.json",
     {"prepare": regen_appconfig_shapes.prepare, "sensitive": True}),
    (regen_marketplace_reporting_shapes, "marketplace-reporting/2018-05-10",
     "marketplace-reporting-request-shapes.json", {}),
    (regen_bcm_pricing_calculator_shapes, "bcm-pricing-calculator/2024-06-19",
     "bcm-pricing-calculator-request-shapes.json", {"prepare": r.drop_timestamp_members}),
    (regen_marketplace_discovery_shapes, "marketplace-discovery/2026-02-05",
     "marketplace-discovery-request-shapes.json", {}),
    (regen_accessanalyzer_shapes, "accessanalyzer/2019-11-01", "accessanalyzer-request-shapes.json", {}),
    (regen_cloudmap_shapes, "servicediscovery/2017-03-14", "cloudmap-request-shapes.json", {}),
    (regen_globalaccelerator_shapes, "globalaccelerator/2018-08-08", "globalaccelerator-request-shapes.json", {}),
    (regen_sesv2_multi_region_endpoint_shapes, "sesv2/2019-09-27",
     "sesv2-multi-region-endpoint-request-shapes.json", {}),
    (regen_detective_shapes, "detective/2018-10-26", "detective-request-shapes.json",
     {"prepare": r.widen_partition_and_region}),
    (regen_appintegrations_shapes, "appintegrations/2020-07-29", "appintegrations-request-shapes.json",
     {"prepare": r.widen_partition_and_region}),
    (regen_ce_shapes, "ce/2017-10-25", "ce-request-shapes.json", {}),
    (regen_cloudcontrol_shapes, "cloudcontrol/2021-09-30", "cloudcontrol-request-shapes.json",
     {"prepare": regen_cloudcontrol_shapes.prepare, "sensitive": True}),
    (regen_codebuild_constraint_shapes, "codebuild/2016-10-06", "codebuild-request-constraints.json",
     {"prepare": regen_codebuild_constraint_shapes.prepare}),
    (regen_tagging_shapes, "resourcegroupstaggingapi/2017-01-26", "tagging-request-shapes.json", {}),
    (regen_opensearch_shapes, "opensearch/2021-01-01", "opensearch-request-shapes.json", {}),
    (regen_elasticsearch_shapes, "es/2015-01-01", "elasticsearch-request-shapes.json", {}),
    (regen_route53_shapes, "route53/2013-04-01", "route53-request-shapes.json",
     {"extend": regen_route53_shapes.add_xml_names}),
    (regen_rum_shapes, "rum/2018-05-10", "rum-request-shapes.json",
     {"prepare": r.drop_blob_and_timestamp_members}),
    (regen_servicequotas_shapes, "service-quotas/2019-06-24", "servicequotas-request-shapes.json", {}),
    (regen_autoscaling_shapes, "autoscaling/2011-01-01", "autoscaling-request-shapes.json",
     {"prepare": r.drop_blob_and_timestamp_members}),
    (regen_mwaa_shapes, "mwaa/2020-07-01", "mwaa-request-shapes.json",
     {"prepare": r.widen_partition_and_region}),
    (regen_textract_shapes, "textract/2018-06-27", "textract-request-shapes.json",
     {"prepare": r.drop_timestamp_members}),
    (regen_control_catalog_shapes, "controlcatalog/2018-05-10", "control-catalog-request-shapes.json",
     {"prepare": regen_control_catalog_shapes.prepare}),
    (regen_kinesisanalytics_shapes, "kinesisanalyticsv2/2018-05-23", "kinesisanalytics-request-shapes.json",
     {"prepare": regen_kinesisanalytics_shapes.prepare}),
    (regen_kinesisvideo_shapes, "kinesisvideo/2017-09-30", "kinesisvideo-request-shapes.json", {}),
    (regen_s3vectors_shapes, "s3vectors/2025-07-15", "s3vectors-request-shapes.json", {}),
    (regen_cloudwatch_shapes, "cloudwatch/2010-08-01", "cloudwatch-request-shapes.json",
     {"prepare": regen_cloudwatch_shapes.prepare, "extend": regen_cloudwatch_shapes.readings}),
    (regen_sagemaker_endpoint_config_shapes, "sagemaker/2017-07-24", "sagemaker-endpoint-config-request-shapes.json",
     {"prepare": regen_sagemaker_endpoint_config_shapes.PREPARE}),
    (regen_sagemaker_training_job_shapes, "sagemaker/2017-07-24", "sagemaker-training-job-request-shapes.json",
     {"prepare": regen_sagemaker_training_job_shapes.PREPARE}),
    (regen_sagemaker_processing_job_shapes, "sagemaker/2017-07-24", "sagemaker-processing-job-request-shapes.json",
     {"prepare": r.drop_timestamp_members}),
    (regen_sagemaker_transform_job_shapes, "sagemaker/2017-07-24", "sagemaker-transform-job-request-shapes.json",
     {"prepare": r.drop_timestamp_members}),
    (regen_elasticbeanstalk_shapes, "elasticbeanstalk/2010-12-01", "elasticbeanstalk-request-shapes.json", {}),
    (regen_xray_shapes, "xray/2016-04-12", "xray-request-shapes.json", {}),
    (regen_sagemaker_runtime_shapes, "sagemaker-runtime/2017-05-13", "sagemaker-runtime-request-shapes.json",
     {"sensitive": True}),
    (regen_securityhub_shapes, "securityhub/2018-10-26", "securityhub-request-shapes.json",
     {"prepare": regen_securityhub_shapes.prepare}),
    (regen_ecr_shapes, "ecr/2015-09-21", "ecr-request-shapes.json", {}),
    (regen_resource_groups_shapes, "resource-groups/2017-11-27", "resource-groups-request-shapes.json", {}),
    (regen_logs_delivery_shapes, "logs/2014-03-28", "logs-delivery-request-shapes.json", {}),
    (regen_wafv2_api_key_shapes, "wafv2/2019-07-29", "wafv2-api-key-request-shapes.json", {}),
    (regen_wafv2_shapes, "wafv2/2019-07-29", "wafv2-request-shapes.json", {"prepare": regen_wafv2_shapes.prepare}),
    (regen_codeartifact_shapes, "codeartifact/2018-09-22", "codeartifact-request-shapes.json",
     {"extend": regen_codeartifact_shapes.readings}),
])
def test_each_constraints_script_runs_the_shared_main_with_its_operations(script, model, output, extra,
                                                                         monkeypatch):
    calls = []
    monkeypatch.setattr(r, "main", lambda argv, **kwargs: calls.append((argv, kwargs)) or 0)

    assert script.main(["--check"]) == 0
    assert calls == [(["--check"], {
        "script": script.__file__,
        "model": Path(model),
        "output": r.REPO_ROOT / "src/main/resources/aws" / output,
        "description": script.__doc__,
        "operations": vendored(script),
        **extra,
    })]


@pytest.mark.parametrize("script, model, output", [
    (regen_payment_cryptography_shapes, "payment-cryptography/2021-09-14",
     "payment-cryptography-request-shapes.json"),
    (regen_payment_cryptography_data_shapes, "payment-cryptography-data/2022-02-03",
     "payment-cryptography-data-request-shapes.json"),
    (regen_cloudfront_keyvaluestore_shapes, "cloudfront-keyvaluestore/2022-07-26",
     "cloudfront-keyvaluestore-request-shapes.json"),
])
def test_each_payment_cryptography_script_runs_the_shared_main_with_every_operation(script, model, output,
                                                                                   monkeypatch):
    # The generator names no operation, so it asks the driver for the model's whole set: an
    # operation the service serves later is covered without anyone adding it to a list.
    calls = []
    monkeypatch.setattr(r, "main", lambda argv, **kwargs: calls.append((argv, kwargs)) or 0)

    assert script.main(["--check"]) == 0
    assert calls == [(["--check"], {
        "script": script.__file__,
        "model": Path(model),
        "output": r.REPO_ROOT / "src/main/resources/aws" / output,
        "description": script.__doc__ or "",
        "constraints": True,
        "prepare": r.widen_partition_and_region,
    })]


def vendored(script) -> tuple[str, ...]:
    """The operations a generator's file carries, which is `OPERATIONS` unless it names more."""
    return getattr(script, "VENDORED", None) or script.OPERATIONS


def test_the_amplify_script_runs_the_shared_main_with_every_operation(monkeypatch):
    calls = []
    monkeypatch.setattr(r, "main", lambda argv, **kwargs: calls.append((argv, kwargs)) or 0)

    assert regen_amplify_shapes.main(["--check"]) == 0
    assert calls == [(["--check"], {
        "script": regen_amplify_shapes.__file__,
        "model": Path("amplify/2017-07-25"),
        "output": r.REPO_ROOT / "src/main/resources/aws/amplify-request-shapes.json",
        "description": regen_amplify_shapes.__doc__,
        "constraints": True,
        "sensitive": True,
        "prepare": regen_amplify_shapes.prepare,
    })]


def test_members_are_named_as_they_are_sent():
    model = {"shapes": {"Id": {"type": "string"}, "Request": {"type": "structure", "required": ["AppId"], "members": {
        "AppId": {"shape": "Id", "locationName": "appId"}, "Name": {"shape": "Id"}}}}}

    assert r.name_members_as_sent(model)["shapes"]["Request"] == {"type": "structure", "required": ["appId"], "members": {
        "appId": {"shape": "Id", "locationName": "appId"}, "Name": {"shape": "Id"}}}

    with pytest.raises(ValueError, match="sent by one name"):
        r.name_members_as_sent({"shapes": {"Request": {"type": "structure", "members": {
            "AppId": {"shape": "Id", "locationName": "id"}, "Id": {"shape": "Id", "locationName": "id"}}}}})


@pytest.mark.parametrize("script, model, prepare, more", [
    (regen_amplifybackend_shapes, "amplifybackend/2020-08-11", r.name_members_as_sent, {}),
    (regen_amplifygen3_shapes, "amplifygen3/2025-09-18", regen_amplifygen3_shapes.prepare, {"union": True}),
    (regen_amplifyuibuilder_shapes, "amplifyuibuilder/2021-08-11", r.widen_partition_and_region, {}),
])
def test_the_other_amplify_scripts_run_the_shared_main_with_every_operation(monkeypatch, script, model, prepare, more):
    calls = []
    monkeypatch.setattr(r, "main", lambda argv, **kwargs: calls.append((argv, kwargs)) or 0)

    assert script.main(["--check"]) == 0
    assert calls == [(["--check"], {
        "script": script.__file__,
        "model": Path(model),
        "output": r.REPO_ROOT / f"src/main/resources/aws/{model.split('/')[0]}-request-shapes.json",
        "description": script.__doc__,
        "constraints": True,
        "prepare": prepare,
        **more,
    })]


def test_the_amplify_enums_take_the_recorded_order_and_refuse_a_stale_one():
    shapes = {name: {"type": "string", "enum": sorted(order)}
              for name, order in regen_amplify_shapes.ENUM_ORDERS.items()}
    prepared = regen_amplify_shapes.prepare({"shapes": shapes})
    assert {name: shape["enum"] for name, shape in prepared["shapes"].items()} == regen_amplify_shapes.ENUM_ORDERS

    shapes["Stage"] = {"type": "string", "enum": ["PRODUCTION", "NEW"]}
    with pytest.raises(SystemExit, match="Stage"):
        regen_amplify_shapes.prepare({"shapes": shapes})


def test_amplify_gen3_lists_enum_values_in_the_order_aws_quotes():
    order = regen_amplifygen3_shapes.ENUM_ORDER
    model = {"shapes": {name: {"type": "string", "enum": sorted(values)} for name, values in order.items()}}

    prepared = regen_amplifygen3_shapes.prepare(model)

    assert {name: shape["enum"] for name, shape in prepared["shapes"].items()} == order


@pytest.mark.parametrize("script", [
    regen_apigateway_documentation_shapes, regen_ecr_shapes, regen_iam_shapes, regen_logs_delivery_shapes,
    regen_resource_groups_shapes, regen_sts_shapes,
    regen_apigateway_stage_shapes,
    regen_securityhub_shapes,
    regen_kinesis_shapes,
    regen_config_shapes,
    regen_rekognition_shapes,
    regen_athena_shapes,
    regen_amp_shapes,
    regen_cognito_shapes,
    regen_cur_shapes,
    regen_stepfunctions_shapes,
    regen_scheduler_shapes,
    regen_pricing_shapes,
    regen_emr_containers_shapes,
    regen_bedrock_shapes,
    regen_bedrock_runtime_shapes,
    regen_lambda_microvm_shapes,
    regen_lambda_event_source_mapping_shapes,
    regen_account_shapes,
    regen_acm_shapes,
    regen_bcm_data_exports_shapes,
    regen_translate_shapes,
    regen_transcribe_shapes,
    regen_identitystore_shapes,
    regen_cognito_identity_shapes,
    regen_appconfig_shapes,
    regen_marketplace_reporting_shapes,
    regen_bcm_pricing_calculator_shapes,
    regen_marketplace_discovery_shapes,
    regen_accessanalyzer_shapes,
    regen_cloudmap_shapes,
    regen_globalaccelerator_shapes,
    regen_sesv2_multi_region_endpoint_shapes,
    regen_detective_shapes,
    regen_appintegrations_shapes,
    regen_ce_shapes,
    regen_rum_shapes,
    regen_servicequotas_shapes,
    regen_autoscaling_shapes,
    regen_tagging_shapes,
    regen_opensearch_shapes,
    regen_elasticsearch_shapes,
    regen_route53_shapes,
    regen_control_catalog_shapes,
    regen_cloudcontrol_shapes,
    regen_codebuild_constraint_shapes,
    regen_mwaa_shapes,
    regen_kinesisanalytics_shapes,
    regen_textract_shapes,
    regen_kinesisvideo_shapes,
    regen_eventbridgev2_shapes,
    regen_s3vectors_shapes,
    regen_cloudwatch_shapes,
    regen_sagemaker_endpoint_config_shapes,
    regen_sagemaker_training_job_shapes,
    regen_sagemaker_processing_job_shapes,
    regen_sagemaker_transform_job_shapes,
    regen_xray_shapes,
    regen_sagemaker_runtime_shapes,
    regen_dynamodbstreams_shapes,
    regen_elasticbeanstalk_shapes,
    regen_wafv2_api_key_shapes,
    regen_wafv2_shapes,
])
def test_each_vendored_constraints_file_carries_its_operations_and_resolves_its_shapes(script):
    doc = json.loads(script.OUTPUT.read_text(encoding="utf-8"))

    # A generator that names no operation carries every one the model names, so the
    # operations are only compared for one that names them.
    if hasattr(script, "OPERATIONS") or hasattr(script, "VENDORED"):
        assert sorted(doc["operations"]) == sorted(vendored(script))
    assert_shapes_resolve(doc)


@pytest.mark.parametrize("script", [
    regen_payment_cryptography_shapes, regen_payment_cryptography_data_shapes,
    regen_cloudfront_keyvaluestore_shapes,
])
def test_each_payment_cryptography_file_carries_every_operation_the_model_names(script):
    # The generator names no operation, so the file carries every operation the model names:
    # an operation the service serves later is checked without anyone adding it to a list.
    pytest.importorskip("botocore")
    try:
        data, _ = r.resolve_botocore_data(None)
    except SystemExit:
        pytest.skip("the botocore data cannot be read here")
    model = r.load_model(data, script.MODEL)

    doc = json.loads(script.OUTPUT.read_text(encoding="utf-8"))

    # An operation the model names without an input has no request to constrain.
    named = {name for name, operation in model["operations"].items() if "input" in operation}
    assert sorted(doc["operations"]) == sorted(named)
    assert_shapes_resolve(doc)


def test_main_leaves_out_an_operation_without_an_input(tmp_path, monkeypatch):
    # An operation the model names without an input has no request to constrain, and the
    # generator that asks for every operation leaves it out.
    model = {"operations": {"Put": {"input": {"shape": "PutRequest"}}, "Nothing": {}},
             "shapes": {"PutRequest": {"type": "structure", "members": {}}}}
    output = tmp_path / "shapes.json"
    monkeypatch.setattr(r, "resolve_botocore_data", lambda explicit: (tmp_path, "botocore test"))
    monkeypatch.setattr(r, "load_model", lambda data, path: model)

    assert r.main(["--output", str(output)], script=__file__, model=Path("x"), output=output,
                  description="test", constraints=True) == 0

    doc = json.loads(output.read_text())
    assert doc["operations"] == {"Put": "PutRequest"}


def assert_shapes_resolve(doc: dict) -> None:
    """Every operation's shape is in the file, and every shape's members resolve to shapes in it."""
    for operation, shape in doc["operations"].items():
        assert shape in doc["shapes"], operation
    for name, shape in doc["shapes"].items():
        named = list(shape.get("members", {}).values())
        named.extend(shape[side] for side in ("member", "key", "value") if side in shape)
        for child in named:
            assert child in doc["shapes"], f"{name} names {child}"


def test_securityhub_shapes_keep_modelled_findings_and_filter_constraints():
    doc = json.loads(regen_securityhub_shapes.OUTPUT.read_text(encoding="utf-8"))
    shapes = doc["shapes"]

    assert shapes["BatchImportFindingsRequestFindingList"]["min"] == 1
    assert shapes["BatchImportFindingsRequestFindingList"]["max"] == 100
    assert shapes["MaxResults"]["min"] == 1
    assert shapes["MaxResults"]["max"] == 100
    assert shapes["RatioScale"]["min"] == 0
    assert shapes["RatioScale"]["max"] == 100
    assert shapes["VerificationState"]["enum"] == ["UNKNOWN", "TRUE_POSITIVE", "FALSE_POSITIVE",
                                                     "BENIGN_POSITIVE"]
    assert shapes["RecordState"]["enum"] == ["ACTIVE", "ARCHIVED"]
    assert "CONTAINS" in shapes["StringFilterComparison"]["enum"]
    assert shapes["AwsSecurityFinding"]["members"]["ProductFields"] == "FieldMap"
    assert shapes["FindingProviderFields"]["members"]["RelatedFindings"] == "RelatedFindingList"
    assert shapes["RelatedFinding"]["required"] == ["ProductArn", "Id"]
    assert list(shapes["Severity"]["members"]) == ["Label"]
    assert shapes["AutomationRulesFindingFilters"]["members"]["ResourceTags"] == "MapFilterList"
    assert "InsightArn" not in shapes["UpdateInsightRequest"]["members"]


def test_rekognition_shapes_keep_constraints_and_leave_image_bytes_to_the_image_validator():
    doc = json.loads(regen_rekognition_shapes.OUTPUT.read_text(encoding="utf-8"))
    shapes = doc["shapes"]

    assert shapes["IndexFacesRequest"]["required"] == ["CollectionId", "Image"]
    assert shapes["PageSize"]["min"] == 0
    assert shapes["PageSize"]["max"] == 4096
    assert shapes["Percent"] == {"type": "float", "min": 0, "max": 100}
    assert shapes["Attributes"]["member"] == "Attribute"
    assert "FACE_OCCLUDED" in shapes["Attribute"]["enum"]
    assert shapes["TagKey"]["pattern"].startswith("^(?!aws:)")
    assert shapes["FaceIdList"]["max"] == 4096
    assert shapes["MaxFacesToIndex"] == {"type": "integer", "min": 1}
    assert shapes["Image"]["members"] == {"S3Object": "S3Object"}
    assert "ImageBlob" not in shapes


def test_kinesis_shapes_keep_tag_bounds_and_leave_wire_types_to_handlers():
    doc = json.loads(regen_kinesis_shapes.OUTPUT.read_text(encoding="utf-8"))
    shapes = doc["shapes"]

    assert doc["operations"]["RegisterStreamConsumer"] == "RegisterStreamConsumerInput"
    assert shapes["TagMap"]["min"] == 1
    assert shapes["TagMap"]["max"] == 200
    assert shapes["TagKey"]["min"] == 1
    assert shapes["TagKey"]["max"] == 128
    assert shapes["TagValue"]["max"] == 256
    assert shapes["TagKeyList"]["min"] == 1
    assert shapes["TagKeyList"]["max"] == 50
    assert "Data" not in shapes["PutRecordInput"]["members"]
    assert "Data" in shapes["PutRecordInput"]["required"]
    assert "Data" in shapes["PutRecordsRequestEntry"]["required"]
    assert "Timestamp" not in shapes["GetShardIteratorInput"]["members"]


def test_dynamodbstreams_shapes_keep_the_measured_enum_order_and_the_timestamp():
    shapes = json.loads(regen_dynamodbstreams_shapes.OUTPUT.read_text(encoding="utf-8"))["shapes"]

    assert shapes["ShardIteratorType"]["enum"] == [
        "AFTER_SEQUENCE_NUMBER", "LATEST", "AT_TIMESTAMP", "AT_SEQUENCE_NUMBER", "TRIM_HORIZON"]
    assert shapes["ShardId"] == {"type": "string", "min": 28, "max": 65}
    assert shapes["SequenceNumber"] == {"type": "string", "min": 21, "max": 40}
    assert shapes["GetShardIteratorInput"]["members"]["Timestamp"] == "Timestamp"
    assert shapes["Timestamp"] == {"type": "timestamp"}


def test_bedrock_runtime_shapes_carry_invoke_model_with_the_measured_trace_order():
    doc = json.loads(regen_bedrock_runtime_shapes.OUTPUT.read_text(encoding="utf-8"))

    assert doc["operations"]["InvokeModel"] == "InvokeModelRequest"
    assert doc["operations"]["InvokeModelWithResponseStream"] == "InvokeModelWithResponseStreamRequest"
    assert doc["shapes"]["Trace"]["enum"] == ["ENABLED", "ENABLED_FULL", "DISABLED"]


def test_bedrock_runtime_prepare_refuses_a_trace_enum_the_model_changed():
    model = {"shapes": {"Trace": {"type": "string", "enum": ["ENABLED", "DISABLED"]}}}

    with pytest.raises(SystemExit):
        regen_bedrock_runtime_shapes.prepare(model)


def test_eventbridgev2_shapes_keep_the_measured_orders_and_the_sensitive_mark():
    doc = json.loads(regen_eventbridgev2_shapes.OUTPUT.read_text(encoding="utf-8"))
    shapes = doc["shapes"]

    assert sorted(doc["operations"]) == ["CreateEventSource", "DeleteEventSource", "DeleteResourcePolicy",
                                         "DescribeEventSource", "GetResourcePolicy", "ListEventSources",
                                         "ListResourcePolicies", "ListTagsForResource", "PutEvents", "PutRawEvents",
                                         "PutResourcePolicy", "RevokeResource", "RotateWebhookCredentials",
                                         "TagResource", "UntagResource", "UpdateEventBus", "UpdateEventSource"]
    assert shapes["WebhookSecretValue"] == {"type": "string", "min": 6, "max": 512, "sensitive": True}
    assert shapes["WebhookMetadataHttpHeaderList"]["max"] == 20
    assert shapes["TagMap"]["max"] == 200
    assert "Time" not in shapes["PutEventsRequestEntry"]["members"]
    assert shapes["PutRawEventsRequestEntry"]["members"]["Data"] == "EventData"
    assert shapes["EventData"] == {"type": "blob", "sensitive": True}
    assert "sensitive" not in shapes["EventMetadataValue"]
    assert {name: shape["enum"] for name, shape in shapes.items() if "enum" in shape} == {
        "WebhookHmacAlgorithm": ["SHA1", "SHA256"],
        "WebhookHmacEncoding": ["BASE64", "HEX"],
        "WebhookSignedMessageComposition": ["TIMESTAMP_DOT_BODY", "BODY", "MESSAGE_ID_DOT_TIMESTAMP_DOT_BODY"],
        "WebhookSecretEncoding": ["RAW", "BASE64"],
        "WebhookDeduplicationType": ["CONTENT_BASED"],
        "DeduplicationType": ["CONTENT_BASED"],
        "LogLevel": ["ERROR", "INFO", "OFF"],
        "IncludePayload": ["ON_ERROR_ONLY", "FULL"],
    }


def test_eventbridgev2_shapes_list_members_in_the_order_aws_walks_them():
    shapes = json.loads(regen_eventbridgev2_shapes.OUTPUT.read_text(encoding="utf-8"))["shapes"]

    assert list(shapes["CreateEventSourceRequest"]["members"]) == [
        "Configuration", "ClientToken", "Name", "Description", "EventBusArn", "Tags"]
    assert list(shapes["UpdateEventSourceRequest"]["members"]) == ["Configuration", "EventSourceArn", "Description"]
    assert list(shapes["UpdateEventBusRequest"]["members"]) == [
        "StorageConfiguration", "Description", "EncryptionConfiguration", "EventBusArn"]
    assert list(shapes["ListEventSourcesRequest"]["members"]) == [
        "MaxResults", "NextToken", "NamePrefix", "EventBusArn"]
    assert list(shapes["RevokeResourceRequest"]["members"]) == ["Arn"]
    assert shapes["RevocableResourceArn"]["max"] == 1011
    assert list(shapes["RotateWebhookCredentialsRequest"]["members"]) == [
        "Credential", "EventSourceArn", "ClientToken"]
    assert list(shapes["WebhookCredential"]["members"]) == [
        "StaticTokenSecretValue", "BasicHttpPassword", "HmacSecretValue"]
    assert list(shapes["WebhookEventsSourceConfiguration"]["members"]) == [
        "DeduplicationConfiguration", "KmsKeyIdentifier", "RoleArn", "LogConfiguration", "MetadataHttpHeaders",
        "AuthConfiguration"]
    assert list(shapes["WebhookHmacAuthConfiguration"]["members"])[:5] == [
        "SecretEncoding", "TimestampPrefix", "MessageIdHttpHeader", "SecretValue", "SignaturePrefix"]
    assert list(shapes["WebhookStaticTokenAuthConfiguration"]["members"]) == ["SecretValue", "TokenHttpHeader"]
    assert list(shapes["WebhookBasicHttpAuthConfiguration"]["members"]) == ["Password", "Username"]


def test_hash_order_follows_java_hash_map():
    assert r.java_hash("name") == 3373707
    assert r.table_size(12) == 16
    assert r.table_size(13) == 32
    assert r.hash_order(["Name", "ClientToken", "Configuration"]) == [
        "Configuration", "ClientToken", "Name"]


def test_hash_order_puts_the_named_members_first_in_their_bucket_only():
    members = ["RetryPolicy", "SqsParameters", "Input"]

    assert r.hash_order(members) == ["Input", "RetryPolicy", "SqsParameters"]
    assert r.hash_order(members, first=("SqsParameters",)) == ["Input", "SqsParameters", "RetryPolicy"]


def test_scheduler_shapes_keep_the_order_aws_answers_in():
    shapes = json.loads(regen_scheduler_shapes.OUTPUT.read_text(encoding="utf-8"))["shapes"]

    assert list(shapes["CreateScheduleInput"]["members"]) == [
        "ScheduleExpression", "EndDate", "FlexibleTimeWindow", "ScheduleExpressionTimezone", "ClientToken", "KmsKeyArn",
        "Description", "Target", "GroupName", "ActionAfterCompletion", "Name", "State", "StartDate"]
    assert shapes["UpdateScheduleInput"] == shapes["CreateScheduleInput"]
    assert list(shapes["Target"]["members"])[:6] == [
        "Input", "EventBridgePutEventsV2Parameters", "SqsParameters", "RetryPolicy", "EcsParameters", "RoleArn"]
    assert shapes["ActionAfterCompletion"]["enum"] == ["DELETE", "NONE"]
    assert shapes["ScheduleState"]["enum"] == ["ENABLED", "DISABLED"]


def test_eventbridgev2_prepare_refuses_an_enum_it_has_no_measured_order_for():
    model = {"operations": {name: {"input": {"shape": "Request"}} for name in regen_eventbridgev2_shapes.OPERATIONS},
             "shapes": {"Request": {"type": "structure", "members": {"Mode": {"shape": "Mode"}}},
                        "Mode": {"type": "string", "enum": ["A", "B"]}}}

    with pytest.raises(SystemExit, match="no measured order for the values of Mode"):
        regen_eventbridgev2_shapes.prepare(model)


def test_eventbridgev2_prepare_refuses_an_enum_whose_values_changed():
    model = {"operations": {name: {"input": {"shape": "Request"}} for name in regen_eventbridgev2_shapes.OPERATIONS},
             "shapes": {"Request": {"type": "structure", "members": {"Level": {"shape": "LogLevel"}}},
                        "LogLevel": {"type": "string", "enum": ["OFF", "ERROR", "INFO", "DEBUG"]}}}

    with pytest.raises(SystemExit, match="LogLevel"):
        regen_eventbridgev2_shapes.prepare(model)


def test_config_shapes_keep_arn_bounds_and_leave_timestamps_to_handlers():
    doc = json.loads(regen_config_shapes.OUTPUT.read_text(encoding="utf-8"))
    shapes = doc["shapes"]

    assert shapes["DescribeConfigurationRecordersRequest"]["members"]["Arn"] == "AmazonResourceName"
    assert shapes["ListTagsForResourceRequest"]["members"]["ResourceArn"] == "AmazonResourceName"
    assert shapes["AmazonResourceName"]["min"] == 1
    assert shapes["AmazonResourceName"]["max"] == 1000
    assert "OrderingTimestamp" not in shapes["Evaluation"]["members"]
    assert "OrderingTimestamp" in shapes["Evaluation"]["required"]


def test_securityhub_shapes_keep_required_findings_and_resource_strings():
    doc = json.loads(regen_securityhub_shapes.OUTPUT.read_text(encoding="utf-8"))
    shapes = doc["shapes"]
    required = shapes["AwsSecurityFinding"]["required"]
    assert required == ["SchemaVersion", "Id", "ProductArn", "GeneratorId", "AwsAccountId",
                        "CreatedAt", "UpdatedAt", "Title", "Description", "Resources"]
    for field in required:
        assert field in shapes["AwsSecurityFinding"]["members"]
    assert shapes["Resource"]["required"] == ["Type", "Id"]
    assert shapes["Resource"]["members"] == {"Type": "NonEmptyString", "Id": "NonEmptyString"}
    assert shapes["ResourceList"]["member"] == "Resource"
    assert shapes["NonEmptyString"]["pattern"] == r".*\S.*"


def test_apigateway_documentation_shapes_keep_path_query_and_body_constraints():
    doc = json.loads(regen_apigateway_documentation_shapes.OUTPUT.read_text(encoding="utf-8"))
    shapes = doc["shapes"]

    assert shapes["CreateDocumentationPartRequest"]["required"] == ["restApiId", "location", "properties"]
    assert shapes["DocumentationPartLocation"]["required"] == ["type"]
    assert shapes["DocumentationPartLocationStatusCode"]["pattern"] == r"^([1-5]\d\d|\*|\s*)$"
    assert "API" in shapes["DocumentationPartType"]["enum"]
    assert shapes["GetDocumentationPartsRequest"]["members"]["locationStatus"] == "LocationStatusType"
    assert shapes["LocationStatusType"]["enum"] == ["DOCUMENTED", "UNDOCUMENTED"]


def test_apigateway_stage_shapes_keep_the_cache_sizes_aws_offers():
    doc = json.loads(regen_apigateway_stage_shapes.OUTPUT.read_text(encoding="utf-8"))
    shapes = doc["shapes"]

    assert shapes["CreateStageRequest"]["members"]["cacheClusterSize"] == "CacheClusterSize"
    assert "0.5" in shapes["CacheClusterSize"]["enum"]


def test_ecr_shapes_name_the_ecr_model_and_its_registry_setting_actions():
    assert regen_ecr_shapes.MODEL == Path("ecr/2015-09-21")
    assert regen_ecr_shapes.OUTPUT.name == "ecr-request-shapes.json"
    assert "PutReplicationConfiguration" in regen_ecr_shapes.OPERATIONS


def test_payment_cryptography_shapes_name_its_model_and_its_control_plane_actions():
    assert regen_payment_cryptography_shapes.MODEL == Path("payment-cryptography/2021-09-14")
    assert regen_payment_cryptography_shapes.OUTPUT.name == "payment-cryptography-request-shapes.json"
    # The generator names no operation, so the file carries the model's whole set.
    assert not hasattr(regen_payment_cryptography_shapes, "OPERATIONS")
    operations = json.loads(regen_payment_cryptography_shapes.OUTPUT.read_text(encoding="utf-8"))["operations"]
    assert "TagResource" in operations
    assert "UpdateAlias" in operations


def test_mwaa_shapes_take_every_partition_and_region():
    doc = json.loads(regen_mwaa_shapes.OUTPUT.read_text())
    role, bucket, key = (doc["shapes"][name]["pattern"] for name in ("IamRoleArn", "S3BucketArn", "KmsKey"))

    for partition, region in (("aws", "us-east-1"), ("aws-cn", "cn-north-1"), ("aws-us-gov", "us-gov-west-1"),
                              ("aws-iso-b", "us-isob-east-1"), ("aws-eusc", "eusc-de-east-1")):
        assert re.fullmatch(role, f"arn:{partition}:iam::123456789012:role/mwaa")
        assert re.fullmatch(bucket, f"arn:{partition}:s3:::bucket")
        assert re.fullmatch(key, f"arn:{partition}:kms:{region}:123456789012:alias/mwaa")
    assert not re.fullmatch(role, "arn:other:iam::123456789012:role/mwaa")


def test_payment_cryptography_shapes_widen_the_partition_the_model_writes():
    doc = json.loads(regen_payment_cryptography_shapes.OUTPUT.read_text(encoding="utf-8"))

    # The model writes the commercial partition; the service writes every partition it serves.
    assert r.COMMERCIAL not in doc["shapes"]["KeyArn"]["pattern"]
    assert r.EVERY_PARTITION in doc["shapes"]["KeyArn"]["pattern"]
    assert r.EVERY_PARTITION in doc["shapes"]["ResourceArn"]["pattern"]


def test_payment_cryptography_shapes_widen_the_region_on_every_pattern_the_model_writes_it():
    doc = json.loads(regen_payment_cryptography_shapes.OUTPUT.read_text(encoding="utf-8"))

    patterns = [shape["pattern"] for shape in doc["shapes"].values() if "pattern" in shape]
    assert not [p for p in patterns if r.COMMERCIAL_REGION in p]
    assert doc["shapes"]["Region"]["pattern"] == r.EVERY_REGION
    for name in ("KeyArn", "KeyArnOrKeyAliasType", "ResourceArn"):
        assert r.EVERY_REGION in doc["shapes"][name]["pattern"]


def test_payment_cryptography_shapes_take_every_published_region_of_its_partition():
    shapes = json.loads(regen_payment_cryptography_shapes.OUTPUT.read_text(encoding="utf-8"))["shapes"]
    partitions = json.loads(
        (regen_payment_cryptography_shapes.OUTPUT.parent / "partitions.json").read_text(encoding="utf-8"))["partitions"]
    regions = [(partition["id"], region["id"]) for partition in partitions for region in partition["regions"]]

    assert len(regions) >= 46
    for partition, region in regions:
        assert re.fullmatch(shapes["Region"]["pattern"], region), region
        key = f"arn:{partition}:payment-cryptography:{region}:000000000000:key/0123456789abcdef"
        alias = f"arn:{partition}:payment-cryptography:{region}:000000000000:alias/team/card-key"
        assert re.fullmatch(shapes["KeyArn"]["pattern"], key), key
        assert re.fullmatch(shapes["ResourceArn"]["pattern"], key), key
        assert re.fullmatch(shapes["KeyArnOrKeyAliasType"]["pattern"], key), key
        assert re.fullmatch(shapes["KeyArnOrKeyAliasType"]["pattern"], alias), alias


@pytest.mark.parametrize("region", [
    "us-gov", "us-gov-west-", "-gov-west-1", "u-gov-west-1", "europe-de-east-1", "US-GOV-WEST-1", "us_gov_west_1",
])
def test_payment_cryptography_shapes_refuse_what_is_not_a_region(region):
    shapes = json.loads(regen_payment_cryptography_shapes.OUTPUT.read_text(encoding="utf-8"))["shapes"]

    assert not re.fullmatch(shapes["Region"]["pattern"], region)
    key = f"arn:aws:payment-cryptography:{region}:000000000000:key/0123456789abcdef"
    for name in ("KeyArn", "KeyArnOrKeyAliasType", "ResourceArn"):
        assert not re.fullmatch(shapes[name]["pattern"], key), name


def test_payment_cryptography_shapes_take_the_key_an_arn_only_member_names():
    doc = json.loads(regen_payment_cryptography_shapes.OUTPUT.read_text(encoding="utf-8"))

    # KeyArn and ResourceArn take the ARN of a key alone; KeyIdentifier also takes an alias.
    assert doc["shapes"]["KeyArn"]["pattern"].endswith("key/[0-9a-zA-Z]{16,64}")
    assert "alias/" not in doc["shapes"]["KeyArn"]["pattern"]
    assert "alias/" in doc["shapes"]["KeyArnOrKeyAliasType"]["pattern"]


WALKED = {
    "Root": {"type": "structure", "members": {"Items": {"shape": "Items"}, "Tags": {"shape": "Tags"}}},
    "Items": {"type": "list", "member": {"shape": "Root"}},
    "Tags": {"type": "map", "key": {"shape": "Key"}, "value": {"shape": "Value"}},
    "Key": {"type": "string"},
    "Value": {"type": "string"},
    "Unused": {"type": "string"},
}


def test_referred_names_a_maps_keys_only_when_asked():
    assert r.referred(WALKED["Root"]) == ["Items", "Tags"]
    assert r.referred(WALKED["Items"]) == ["Root"]
    assert r.referred(WALKED["Tags"]) == ["Value"]
    assert r.referred(WALKED["Tags"], keys=True) == ["Key", "Value"]
    assert r.referred(WALKED["Key"]) == []


def test_reached_names_each_shape_once_through_a_cycle():
    names = r.reached(["Root", "Root"], lambda name: r.referred(WALKED[name]))

    assert sorted(names) == ["Items", "Root", "Tags", "Value"]


def test_build_refuses_an_input_with_located_members_inside_another_shape():
    shapes = {
        "Outer": {"type": "structure", "members": {"Inner": {"shape": "Inner"}}},
        "Inner": {"type": "structure", "members": {"Id": {"shape": "Text", "location": "uri"}}},
        "Text": {"type": "string"},
    }
    operations = {"A": {"input": {"shape": "Outer"}}, "B": {"input": {"shape": "Inner"}}}

    with pytest.raises(ValueError, match="Outer holds Inner"):
        r.build({"operations": operations, "shapes": shapes}, "botocore", "generator")


@pytest.mark.parametrize("order, message", [
    ({}, "no measured order for the values of Status"),
    ({"Status": ["DONE", "STOPPED"]}, "not the measured"),
])
def test_an_enum_whose_values_were_not_measured_stops_the_generator(order, message):
    model = {"shapes": {"Status": {"type": "string", "enum": ["DONE", "RUNNING"]}}}
    with pytest.raises(SystemExit, match=message):
        r.order_enum_values(model, order, ["Status"])


def test_an_enum_takes_the_measured_order():
    model = {"shapes": {"Status": {"type": "string", "enum": ["DONE", "RUNNING"]}, "Name": {"type": "string"}}}
    r.order_enum_values(model, {"Status": ["RUNNING", "DONE"]}, ["Name", "Status"])
    assert model["shapes"]["Status"]["enum"] == ["RUNNING", "DONE"]


def test_route_53_shapes_name_the_elements_of_a_list_and_the_members_outside_the_body():
    model = {"shapes": {
        "Input": {"type": "structure", "members": {"Id": {"shape": "Id", "location": "uri"},
                                                   "Blocks": {"shape": "Blocks"}, "Changes": {"shape": "Changes"}}},
        "Blocks": {"type": "list", "member": {"shape": "Id", "locationName": "Cidr"}},
        "Changes": {"type": "list", "member": {"shape": "Id"}},
        "Id": {"type": "string"}}}
    document = {"shapes": {"Input": {}, "Blocks": {}, "Changes": {}, "Id": {}}}

    regen_route53_shapes.add_xml_names(model, document)

    assert document["shapes"] == {"Input": {"located": ["Id"]}, "Blocks": {"element": "Cidr"},
                                  "Changes": {"element": "member"}, "Id": {}}
