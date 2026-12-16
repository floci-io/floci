"""Tests for regen_eventbridgev2_universal_targets.

Run with: pytest tools/aws -q  (or: make aws-data-test)
"""
from __future__ import annotations

import json

import pytest

import regen_eventbridgev2_universal_targets as r


def model(service_id: str, operations: dict[str, str | None], **shapes: list[str] | None) -> dict:
    """A model whose operations name their input shapes, and whose shapes list the required members given."""
    return {
        "metadata": {"serviceId": service_id},
        "operations": {name: ({"input": {"shape": shape}} if shape else {}) for name, shape in operations.items()},
        "shapes": {shape: ({"required": required} if required is not None else {}) for shape, required in shapes.items()},
    }


SQS = model("SQS", {"SendMessage": "SendMessageRequest", "ListQueues": "ListQueuesRequest", "PurgeQueue": None},
            SendMessageRequest=["QueueUrl", "MessageBody"], ListQueuesRequest=None)
STS = model("STS", {"AssumeRole": "AssumeRoleRequest", "GetCallerIdentity": "Empty"},
            AssumeRoleRequest=["RoleArn"], Empty=[])


@pytest.mark.parametrize("service_id, name", [
    ("CloudWatch Logs", "cloudwatchlogs"),
    ("SFN", "sfn"),
    ("Database Migration Service", "databasemigration"),
    ("Elastic Load Balancing v2", "elasticloadbalancingv2"),
    ("Redshift Data", "redshiftdata"),
    ("Directory Service", "directory"),
    ("Cost and Usage Report Service", "costandusagereport"),
    ("ServiceDiscovery", "servicediscovery"),
    ("Service", "service"),
])
def test_a_service_is_named_as_step_functions_names_it(service_id, name):
    assert r.service_name(service_id) == name


def test_each_supported_operation_gives_its_required_members_in_order():
    doc = r.build({"sqs": SQS, "sts": STS},
                  {"services": ["sqs", "sts"], "unsupportedOperations": {"sts": ["AssumeRole"]}}, "botocore test")
    assert doc["_source"]["botocore"] == "botocore test"
    assert doc["services"] == {
        "sqs": {"listQueues": [], "purgeQueue": [], "sendMessage": ["QueueUrl", "MessageBody"]},
        "sts": {"getCallerIdentity": []},
    }


def test_a_service_the_page_does_not_list_or_no_model_gives_is_left_out():
    source = {"services": ["sqs", "tnb"], "unsupportedOperations": {}}
    assert list(r.build({"sqs": SQS, "sts": STS}, source, "botocore test")["services"]) == ["sqs"]
    assert r.missing({"sqs": SQS, "sts": STS}, source) == ["tnb"]


def test_the_file_has_one_action_per_line_and_ends_with_a_newline():
    doc = r.build({"sqs": SQS}, {"services": ["sqs"], "unsupportedOperations": {}}, "botocore test")
    text = r.render(doc)
    assert json.loads(text) == doc
    assert '   "sendMessage": ["QueueUrl", "MessageBody"]\n' in text
    assert text.endswith("}\n")


def test_two_different_models_with_one_name_are_refused_and_the_same_model_is_read_once(tmp_path):
    for directory, loaded in (("sqs", SQS), ("sqs2", SQS), ("other", model("SQS", {"Other": None}))):
        version = tmp_path / directory / "2012-11-05"
        version.mkdir(parents=True)
        (version / "service-2.json").write_text(json.dumps(loaded), encoding="utf-8")
    (tmp_path / "other").rename(tmp_path / "zother")
    with pytest.raises(SystemExit, match="sqs: sqs and zother"):
        r.load_models(tmp_path)
    (tmp_path / "zother" / "2012-11-05" / "service-2.json").unlink()
    (tmp_path / "zother" / "2012-11-05" / "service-2.json").write_text(json.dumps(SQS), encoding="utf-8")
    assert list(r.load_models(tmp_path)) == ["sqs"]
