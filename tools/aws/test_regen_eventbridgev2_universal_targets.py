"""Tests for regen_eventbridgev2_universal_targets.

Run with: pytest tools/aws -q  (or: make aws-data-test)
"""
from __future__ import annotations

import json

import pytest

import regen_eventbridgev2_universal_targets as r


def model(service_id: str, operations: dict[str, str | None], signing: str | None = None, prefix: str = "svc",
          **shapes: list[str] | None) -> dict:
    """A model whose operations name their input shapes, and whose shapes list the required members given."""
    metadata = {"serviceId": service_id, "endpointPrefix": prefix}
    if signing:
        metadata["signingName"] = signing
    return {
        "metadata": metadata,
        "operations": {name: ({"input": {"shape": shape}} if shape else {}) for name, shape in operations.items()},
        "shapes": {shape: ({"required": required} if required is not None else {}) for shape, required in shapes.items()},
    }


def build(models: dict, source: dict, scope=None, codes=None, statuses=None, spellings=None, templated=None,
          prefixes=None, unsupported=None, parameters=None, dead_letter="", extended=None) -> dict:
    return r.build(models, source, "botocore test", scope or {}, codes or {}, statuses or {}, spellings or {},
                   templated or {}, prefixes or [], unsupported or {}, parameters or {}, dead_letter, extended or {})


def declaring(service: dict, *shapes: str) -> dict:
    """The model with its first operation declaring the exception shapes given."""
    operation = next(iter(service["operations"].values()), None)
    if operation is None:
        operation = service["operations"].setdefault("Declare", {})
    operation["errors"] = [{"shape": shape} for shape in shapes]
    return service


def exception(code: str | None = None, status: int | None = None) -> dict:
    error = {}
    if code:
        error["code"] = code
    if status:
        error["httpStatusCode"] = status
    return {"exception": True, "error": error}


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
    doc = build({"sqs": SQS, "sts": STS},
                {"services": ["sqs", "sts"], "unsupportedOperations": {"sts": ["AssumeRole"]}})
    assert doc["_source"]["botocore"] == "botocore test"
    assert doc["services"] == {
        "sqs": {"listQueues": [], "purgeQueue": [], "sendMessage": ["QueueUrl", "MessageBody"]},
        "sts": {"getCallerIdentity": []},
    }


def test_a_service_the_page_does_not_list_or_no_model_gives_is_left_out():
    source = {"services": ["sqs", "tnb"], "unsupportedOperations": {}}
    assert list(build({"sqs": SQS, "sts": STS}, source)["services"]) == ["sqs"]
    assert r.missing({"sqs": SQS, "sts": STS}, source) == ["tnb"]


def test_the_file_has_one_action_per_line_and_ends_with_a_newline():
    doc = build({"sqs": SQS}, {"services": ["sqs"], "unsupportedOperations": {}})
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


def one(models: dict, **kwargs) -> dict:
    return build(models, {"services": list(models), "unsupportedOperations": {}}, **kwargs)


def test_the_namespace_is_the_signing_name_else_the_endpoint_prefix_through_the_scope_table():
    signed = model("Step Functions", {}, signing="states", prefix="states")
    prefixed = model("Prefixed", {}, prefix="prefixed")
    mapped = model("Monitoring", {}, signing="monitoring")
    doc = one({"sfn": signed, "prefixed": prefixed, "cloudwatch": mapped}, scope={"monitoring": "cloudwatch"})
    assert doc["namespaces"] == {"sfn": "states", "prefixed": "prefixed", "cloudwatch": "cloudwatch"}


def test_a_modeled_access_denied_exception_gives_its_wire_code_and_status():
    sns = model("SNS", {}, AuthorizationErrorException=None)
    sns["shapes"]["AuthorizationErrorException"] = exception("AuthorizationError", 403)
    ecs = model("ECS", {}, AccessDeniedException=None)
    ecs["shapes"]["AccessDeniedException"] = exception()
    other = model("Other", {}, Unrelated=None)
    other["shapes"]["Unrelated"] = exception("Throttled", 429)
    declaring(sns, "AuthorizationErrorException")
    declaring(ecs, "AccessDeniedException")
    declaring(other, "Unrelated")
    assert one({"sns": sns, "ecs": ecs, "other": other})["accessDenied"] == {
        "ecs": {"code": "AccessDeniedException", "status": 400},
        "sns": {"code": "AuthorizationError", "status": 403},
    }


def test_two_access_denied_exceptions_in_one_model_are_refused():
    both = model("Both", {}, First=None, Second=None)
    both["shapes"]["First"] = exception("AccessDenied")
    both["shapes"]["Second"] = exception("AccessDeniedException")
    declaring(both, "First", "Second")
    with pytest.raises(SystemExit, match="several access denied errors"):
        one({"both": both})


def test_a_measured_code_fills_a_service_whose_model_has_none():
    doc = one({"sqs": SQS}, codes={"sqs": ("AccessDenied", "https://example.test/pull/1")})
    assert doc["accessDenied"] == {"sqs": {"code": "AccessDenied", "status": 400}}


def test_a_measured_status_replaces_the_400_of_a_measured_code():
    codes = {"sqs": ("AccessDenied", "https://example.test")}
    doc = one({"sqs": SQS}, codes=codes, statuses={"sqs": (403, "https://example.test")})
    assert doc["accessDenied"] == {"sqs": {"code": "AccessDenied", "status": 403}}
    with pytest.raises(SystemExit, match="not needed"):
        one({"sqs": SQS}, codes=codes, statuses={"sqs": (400, "https://example.test")})
    with pytest.raises(SystemExit, match="no measured code"):
        one({"sqs": SQS}, statuses={"sqs": (403, "https://example.test")})
    with pytest.raises(SystemExit, match="cites no https"):
        one({"sqs": SQS}, codes=codes, statuses={"sqs": (403, "by hand")})


def test_a_measured_code_for_a_modeled_service_is_refused():
    ecs = model("ECS", {}, AccessDeniedException=None)
    ecs["shapes"]["AccessDeniedException"] = exception()
    declaring(ecs, "AccessDeniedException")
    with pytest.raises(SystemExit, match="not needed"):
        one({"ecs": ecs}, codes={"ecs": ("AccessDeniedException", "https://example.test")})


def test_a_measured_entry_without_an_https_link_is_refused():
    with pytest.raises(SystemExit, match="cites no https"):
        one({"sqs": SQS}, codes={"sqs": ("AccessDenied", "measured by hand")})
    with pytest.raises(SystemExit, match="cites no https"):
        one({"sqs": SQS}, codes={"sqs": ("AccessDenied", "https://example.test")},
            spellings={"sqs": ("sqs:sendmessage", "measured by hand")})


@pytest.mark.parametrize("written, spelling", [("SNS:TagResource", "upper-namespace"), ("sqs:sendmessage", "lower")])
def test_a_measured_spelling_is_derived_from_the_text_written(written, spelling):
    namespace = written.split(":")[0].lower()
    svc = model(namespace, {}, signing=namespace)
    doc = one({namespace: svc}, codes={namespace: ("AccessDenied", "https://example.test")},
              spellings={namespace: (written, "https://example.test")})
    assert doc["accessDenied"][namespace]["spelling"] == spelling


def test_a_spelling_the_plain_form_gives_or_for_a_service_with_no_code_is_refused():
    lam = model("Lambda", {}, signing="lambda")
    codes = {"lambda": ("AccessDeniedException", "https://example.test")}
    with pytest.raises(SystemExit, match="neither"):
        one({"lambda": lam}, codes=codes, spellings={"lambda": ("lambda:InvokeFunction", "https://example.test")})
    with pytest.raises(SystemExit, match="no access denied code"):
        one({"lambda": lam}, spellings={"lambda": ("LAMBDA:Invoke", "https://example.test")})


@pytest.mark.parametrize("written, name", [
    ("ModifyDBInstance", "ModifyDbInstance"),
    ("CreateOpenIDConnectProvider", "CreateOpenIdConnectProvider"),
    ("PutItem", "PutItem"),
    ("DynamoDB", "DynamoDb"),
    ("CloudWatch Logs", "CloudWatchLogs"),
    ("Elastic Load Balancing v2", "ElasticLoadBalancingV2"),
    ("EC2", "Ec2"),
])
def test_a_class_of_the_java_sdk_is_named_word_by_word(written, name):
    assert r.sdk_name(written) == name


def test_the_sdk_name_of_a_service_leaves_out_the_vendor_and_service():
    doc = one({"config": model("Config Service", {}), "s3control": model("S3 Control", {})})
    assert doc["sdkNames"] == {"config": "Config", "s3control": "S3Control"}


def test_the_services_that_give_an_extended_request_id_are_measured():
    s3 = {"s3": model("S3", {})}
    assert one(s3, extended={"s3": "https://example.test"})["extendedRequestIds"] == ["s3"]
    with pytest.raises(SystemExit, match="is not generated"):
        one(s3, extended={"kinesis": "https://example.test"})
    with pytest.raises(SystemExit, match="cites no https"):
        one(s3, extended={"s3": "by hand"})


def test_the_throttling_codes_are_rendered_on_one_line():
    doc = one({"sqs": model("SQS", {})})
    assert doc["throttlingCodes"] == r.THROTTLING_CODES
    assert f' "throttlingCodes": {json.dumps(r.THROTTLING_CODES)},\n' in r.render(doc)


def test_the_new_members_are_rendered_one_service_per_line_with_sorted_keys():
    sqs = model("SQS", {}, signing="sqs")
    doc = one({"sqs": sqs}, codes={"sqs": ("AccessDenied", "https://example.test")},
              spellings={"sqs": ("sqs:sendmessage", "https://example.test")})
    text = r.render(doc)
    assert json.loads(text) == doc
    assert '  "sqs": "sqs"\n }' in text
    assert '  "sqs": {"code": "AccessDenied", "spelling": "lower", "status": 400}\n },\n' in text


TEMPLATED = {"targets": [
    {"service": "Amazon SQS", "operations": ["SendMessage"],
     "references": ["https://docs.aws.amazon.com/AWSSimpleQueueService/latest/APIReference/API_SendMessage.html"],
     "parameters": ["SqsParameters"]},
    {"service": "Firehose", "operations": ["PutRecord"],
     "references": ["https://docs.aws.amazon.com/firehose/latest/APIReference/API_PutRecord.html"], "parameters": []},
    {"service": "Step Functions", "operations": ["StartExecution"],
     "references": ["https://docs.aws.amazon.com/step-functions/latest/apireference/API_StartExecution.html"],
     "parameters": []},
    {"service": "EventBridge", "operations": ["PutEvents"],
     "references": ["https://docs.aws.amazon.com/eventbridge/latest/APIReference/API_PutEvents.html"],
     "parameters": ["EventBridgeParameters"]},
    {"service": "Custom bus", "operations": ["PutEvents", "PutRawEvents"],
     "references": ["https://docs.aws.amazon.com/eventbridgev2/latest/APIReference/API_PutEvents.html",
                    "https://docs.aws.amazon.com/eventbridgev2/latest/APIReference/API_PutRawEvents.html"],
     "parameters": ["EventBridgePutEventsV2Parameters", "EventBridgePutRawEventsParameters"]},
    {"service": "Unmodeled", "operations": ["Gone"], "references": ["https://docs.aws.amazon.com/x/API_Gone.html"],
     "parameters": []},
], "deadLetter": {"quote": "q", "service": "Amazon SQS", "actions": ["sqs:SendMessage"]}}


def test_a_templated_operation_resolves_to_the_one_model_with_it_else_the_one_the_page_names():
    models = {
        "sqs": model("SQS", {"SendMessage": None}, signing="sqs"),
        "firehose": model("Firehose", {"PutRecord": None}, signing="firehose"),
        "kinesis": model("Kinesis", {"PutRecord": None}, signing="kinesis"),
        "sfn": model("SFN", {"StartExecution": None}, signing="states"),
        "eventbridge": model("EventBridge", {"PutEvents": None}, signing="events"),
        "eventbridgev2": model("EventBridgeV2", {"PutEvents": None, "PutRawEvents": None}, signing="events"),
    }
    resolved, parameters, notes = r.resolve_templated(models, TEMPLATED, {})
    assert resolved == {"firehose": ["firehose:putRecord"], "sqs": ["sqs:sendMessage"],
                        "states": ["sfn:startExecution"],
                        "events": ["eventbridge:putEvents", "eventbridgev2:putEvents", "eventbridgev2:putRawEvents"]}
    assert parameters == {"events": {"EventBridgeParameters": "eventbridge:putEvents",
                                     "EventBridgePutEventsV2Parameters": "eventbridgev2:putEvents",
                                     "EventBridgePutRawEventsParameters": "eventbridgev2:putRawEvents"},
                          "sqs": {"SqsParameters": "sqs:sendMessage"}}
    assert any("Gone resolves to 0 models" in note for note in notes)


def test_a_namespace_of_several_templated_targets_a_parameters_member_does_not_tell_apart_is_refused():
    models = {"eventbridge": model("EventBridge", {"PutEvents": None}, signing="events"),
              "eventbridgev2": model("EventBridgeV2", {"PutEvents": None}, signing="events")}
    link = "https://docs.aws.amazon.com/eventbridge/latest/APIReference/API_PutEvents.html"
    linkv2 = "https://docs.aws.amazon.com/eventbridgev2/latest/APIReference/API_PutEvents.html"
    one_bare = {"targets": [{"service": "EventBridge", "operations": ["PutEvents"], "references": [link],
                             "parameters": ["EventBridgeParameters"]},
                            {"service": "Custom bus", "operations": ["PutEvents"], "references": [linkv2],
                             "parameters": []}]}
    with pytest.raises(SystemExit, match="not each told apart by a parameters member"):
        r.resolve_templated(models, one_bare, {})
    twice = {"targets": [{"service": "EventBridge", "operations": ["PutEvents"], "references": [link],
                          "parameters": ["EventBridgeParameters"]},
                         {"service": "Custom bus", "operations": ["PutEvents"], "references": [linkv2],
                          "parameters": ["EventBridgeParameters"]}]}
    with pytest.raises(SystemExit, match="EventBridgeParameters is listed for two templated targets of events"):
        r.resolve_templated(models, twice, {})


def test_the_dead_letter_action_resolves_to_the_one_service_of_its_namespace_that_has_it():
    models = {"sqs": model("SQS", {"SendMessage": None}, signing="sqs"),
              "sns": model("SNS", {"Publish": None}, signing="sns")}
    assert r.resolve_dead_letter(models, TEMPLATED, {}) == "sqs:sendMessage"


@pytest.mark.parametrize("actions, models, refusal", [
    (["sqs:SendMessage", "sqs:GetQueueUrl"], {"sqs": model("SQS", {"SendMessage": None}, signing="sqs")},
     "allows 2 actions"),
    (["sqs:SendMessage"], {"sns": model("SNS", {"Publish": None}, signing="sns")}, "resolves to 0 services"),
    (["sqs:SendMessage"], {"a": model("A", {"SendMessage": None}, signing="sqs"),
                           "b": model("B", {"SendMessage": None}, signing="sqs")}, "resolves to 2 services"),
])
def test_a_dead_letter_page_that_allows_no_one_action_is_refused(actions, models, refusal):
    page = {"deadLetter": {"quote": "q", "service": "Amazon SQS", "actions": actions}}
    with pytest.raises(SystemExit, match=refusal):
        r.resolve_dead_letter(models, page, {})


def test_a_templated_operation_two_models_have_that_the_page_does_not_tell_apart_is_left_out():
    models = {"a": model("A", {"Run": None}), "b": model("B", {"Run": None})}
    targets = {"targets": [{"service": "C", "operations": ["Run"], "references": ["https://docs.aws.amazon.com/c/x"],
                            "parameters": []}]}
    resolved, parameters, notes = r.resolve_templated(models, targets, {})
    assert resolved == {}
    assert parameters == {}
    assert "resolves to 0 models" in notes[0]


def test_the_unsupported_prefixes_are_rendered_in_the_page_order():
    doc = one({"sqs": SQS}, prefixes=["get", "batchGet"])
    assert json.loads(r.render(doc))["unsupportedPrefixes"] == ["get", "batchGet"]


def test_a_measured_unsupported_action_gives_how_the_refusal_writes_it():
    doc = one({"sqs": SQS}, prefixes=["get"],
              unsupported={"sqs:sendMessage": ("SendMessage API", "https://example.test")})
    assert doc["schedulerUnsupported"] == {"sqs:sendMessage": "SendMessage API"}
    assert json.loads(r.render(doc))["schedulerUnsupported"] == {"sqs:sendMessage": "SendMessage API"}


def test_a_measured_unsupported_service_is_named_without_an_action():
    doc = one({"sqs": SQS}, prefixes=["send"], unsupported={"sqs": ("aws-sdk:sqs service", "https://example.test")})
    assert doc["schedulerUnsupported"] == {"sqs": "aws-sdk:sqs service"}


@pytest.mark.parametrize("target, evidence, refusal", [
    ("sqs:noSuch", "https://example.test", "is not generated"),
    ("sns:sendMessage", "https://example.test", "is not generated"),
    ("sns", "https://example.test", "is not generated"),
    ("sqs:", "https://example.test", "is not generated"),
    ("sqs:sendMessage", "measured by hand", "cites no https"),
])
def test_a_measured_unsupported_action_that_is_not_generated_or_not_cited_is_refused(target, evidence, refusal):
    with pytest.raises(SystemExit, match=refusal):
        one({"sqs": SQS}, unsupported={target: ("X", evidence)})


def test_a_measured_unsupported_action_a_prefix_covers_is_refused():
    with pytest.raises(SystemExit, match="not needed"):
        one({"sqs": SQS}, prefixes=["send"], unsupported={"sqs:sendMessage": ("SendMessage", "https://example.test")})


def test_the_templated_targets_are_rendered_one_namespace_per_line():
    doc = one({"sqs": SQS}, templated={"sqs": ["sqs:sendMessage"]},
              parameters={"sqs": {"SqsParameters": "sqs:sendMessage"}}, dead_letter="sqs:sendMessage")
    text = r.render(doc)
    parsed = json.loads(text)
    assert parsed["templatedTargets"] == {"sqs": ["sqs:sendMessage"]}
    assert parsed["templatedParameters"] == {"sqs": {"SqsParameters": "sqs:sendMessage"}}
    assert parsed["deadLetter"] == "sqs:sendMessage"
    assert '  "sqs": ["sqs:sendMessage"]\n },\n' in text
    assert '  "sqs": {"SqsParameters": "sqs:sendMessage"}\n },\n "deadLetter": "sqs:sendMessage"\n}\n' in text


@pytest.mark.parametrize("member, named", [
    ("QueueUrl", "QueueUrl"), ("taskDefinition", "TaskDefinition"), ("AWSAccountIds", "AwsAccountIds"),
    ("IPAddressVersion", "IpAddressVersion"), ("SSHPublicKey", "SshPublicKey"), ("VPCId", "VpcId"),
    ("InstanceOSUser", "InstanceOSUser"), ("SSECustomerKeyMD5", "SseCustomerKeyMD5"), ("ACL", "Acl"), ("S", "S"),
    ("package", "PackageValue"), ("Default", "DefaultValue"), ("Equals", "EqualsValue"), ("Type", "Type"),
    ("NotifyAll", "NotifyAllValue")])
def test_a_member_is_named_as_the_java_sdk_names_it(member, named):
    assert r.member_name(model("Svc", {}, Shape=None), "Shape", member) == named


def test_the_type_member_of_a_union_is_a_reserved_name():
    union = model("Svc", {}, Shape=None)
    union["shapes"]["Shape"]["union"] = True
    assert r.member_name(union, "Shape", "Type") == "TypeValue"


def test_a_member_the_sdk_renames_has_that_name_in_its_own_shape_only():
    sns = model("SNS", {}, AddPermissionInput=None, Other=None)
    assert r.member_name(sns, "AddPermissionInput", "ActionName") == "ActionNames"
    assert r.member_name(sns, "Other", "ActionName") == "ActionName"


def test_a_streamed_payload_is_required_after_the_required_members():
    s3 = model("S3", {"PutObject": "Put", "PutAcl": "Acl"}, Put=["Bucket"], Acl=["Bucket"], Blob=None, Plain=None)
    s3["shapes"]["Put"].update(payload="Body", members={"Body": {"shape": "Blob", "streaming": True}})
    s3["shapes"]["Acl"].update(payload="Policy", members={"Policy": {"shape": "Plain"}})
    assert one({"s3": s3})["services"]["s3"] == {"putAcl": ["Bucket"], "putObject": ["Bucket", "Body"]}
