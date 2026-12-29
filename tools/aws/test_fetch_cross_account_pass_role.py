#!/usr/bin/env python3
"""Tests for fetch_cross_account_pass_role.py, on checks and recordings laid out as AWS's evaluation suite lays out its
refusals of a role, or a Lambda network connector, of another account."""

from __future__ import annotations

import io
import json
import tarfile
from pathlib import Path

import pytest

import fetch_cross_account_pass_role as f

COMMIT = "f" * 40
REFUSED = "Cross-account pass role is not allowed."
CONNECTOR_REFUSED = "Cross-account pass lambda-network-connector is not allowed."

# EKS's check of every create passing a role, as the suite writes it: the calls in a dict of lambdas a loop answers, the
# role another account's from a function of the check, and a value that is no ARN passed straight.
EKS = '''
def _expect_error(fn):
    try:
        fn()
    except ClientError as exc:
        err = exc.response.get("Error", {})
        return err.get("Code", ""), err.get("Message", "")


def _foreign_role_arn(ctx, label):
    """A role ARN in a different account."""
    return f"arn:aws:iam::111122223333:role/{ctx.unique_name('sim2real-behav-' + label)}"


def run(ctx):
    c = ctx.client("eks")
    foreign = _foreign_role_arn(ctx, "eks-foreign-role-")
    local = _local_role_arn(ctx)
    positive_calls = {"CreateCluster": lambda: c.create_cluster(name="bad name!", roleArn=local)}
    for op, fn in positive_calls.items():
        code, msg = _expect_error(fn)
        assert code != "AccessDeniedException"
        assert code != "InvalidParameterException" or msg
    pass_role_calls = {
        "CreateCluster": lambda: c.create_cluster(name="bad name!", roleArn=foreign),
        "CreateNodegroup": lambda: c.create_nodegroup(clusterName="ghost", nodegroupName="ng", nodeRole=foreign),
    }
    for op, fn in pass_role_calls.items():
        code, msg = _expect_error(fn)
        assert code == "AccessDeniedException", f"{op} -> {code}: {msg}"
        assert msg == "Cross-account pass role is not allowed.", f"{op} -> unexpected message: {msg!r}"
        assert "pass role" not in msg.lower() or code
    code, msg = _expect_error(lambda: c.create_cluster(name=ctx.unique_name("x-"), roleArn="not-an-arn"))
    assert code == "AccessDeniedException"
    assert msg == "Cross-account pass role is not allowed."
'''

# Pinpoint's check of each destination kind: the expected message held in a dict the check compares an entry of, the
# role nested in the destination a loop gives a lambda as its default.
PINPOINT = '''
def run(ctx):
    client = ctx.client("pinpoint-sms-voice")
    fake_role_arn = f"arn:aws:iam::123456789012:role/{ctx.unique_name('fake-role-')}"
    attempts = {
        "sns": {"SnsDestination": {"TopicArn": "arn:aws:sns:us-east-1:123456789012:t"}},
        "logs": {"CloudWatchLogsDestination": {"LogGroupArn": "lg", "IamRoleArn": fake_role_arn}},
    }
    expected_messages = {"sns": "Access Denied", "logs": "Cross-account pass role is not allowed."}
    for kind, destination in attempts.items():
        code, message = _error_code(
            lambda destination=destination: client.create_configuration_set_event_destination(
                ConfigurationSetName="cfg", EventDestinationName=f"sim2real-{kind}-dest",
                EventDestination=destination))
        assert code == "AccessDeniedException"
        assert message == expected_messages[kind]
'''

# DLM's check: the call in a function of the check passed by name, the role named in the function around it, and an
# error its botocore model does not have.
DLM = '''
def run(ctx):
    dlm = ctx.client("dlm")
    bad_role_arn = "arn:aws:iam::111122223333:user/not-a-role"

    def _attempt():
        return dlm.create_lifecycle_policy(ExecutionRoleArn=bad_role_arn, Description="d", State="ENABLED")

    code, message = _error(_attempt)
    assert code == "AccessDeniedException"
    assert message == "Cross-account pass role is not allowed."
'''

# SNS's check of a feedback role: an account picked by a conditional, the role read where the attribute is one of the
# table's, and a call naming another attribute, whose value is no role.
SNS = '''
ROLE_ATTRIBUTE = "SQSFailureFeedbackRoleArn"


def run(ctx):
    sns = ctx.client("sns")
    other_account = "123456789012" if ctx.account != "123456789012" else "123456789013"
    foreign_role = f"arn:aws:iam::{other_account}:role/sim2real-behav-sns-not-ours"
    code, msg = _error(lambda: sns.set_topic_attributes(
        TopicArn=topic, AttributeName=ROLE_ATTRIBUTE, AttributeValue=foreign_role))
    assert code == "AuthorizationError"
    assert msg == "Cross-account pass role is not allowed."
    code, msg = _error(lambda: sns.set_topic_attributes(TopicArn=topic, AttributeName="Policy", AttributeValue="x"))
    assert (code, msg) == ("AuthorizationError", "Cross-account pass role is not allowed.")
'''

# A CloudFormation check: the stack's template names the role, so the call it compares the answer of names none.
CFN = '''
_REJECTED = "Cross-account pass role is not allowed. (Service: Dlm, Status Code: 403)"


def run(ctx):
    cf = ctx.client("cloudformation")
    reason = _reason(cf.create_stack(StackName="s", TemplateBody="{}"))
    assert reason == _REJECTED
'''

# A check formatting the whole role in, which the suite does not let a reader read.
FORMATTED = '''
def run(ctx, role):
    eks = ctx.client("eks")
    code, msg = _error(lambda: eks.create_nodegroup(clusterName="c", nodegroupName="n", nodeRole=f"{role}"))
    assert code == "AccessDeniedException"
    assert msg == "Cross-account pass role is not allowed."
'''

# A check only looking for the words in an answer, which compares no message with it.
UNCOMPARED = '''
def run(ctx):
    eks = ctx.client("eks")
    if "cross-account pass role" in msg.lower():
        raise AssertionError(eks.create_cluster(name="n", roleArn="arn:aws:iam::111122223333:role/r"))
'''


def recording(service: str, operation: str, body: dict, output: dict, match: dict | None = None,
              bindings: list[dict] | None = None) -> str:
    step = {"index": 1, "phase": "task", "service": service, "operation": operation,
            "input": {"method": "POST", "path": "/", "headers": {}, "body": body}, "output": output,
            "match": match or {"mode": "golden"}}
    return json.dumps({"schema": "wire", "bindings": bindings or [], "steps": [step]})


KAFKA = recording("kafka", "CreateReplicator",
                  {"replicatorName": "r", "serviceExecutionRoleArn": "not-an-iam-role-arn"},
                  {"status": 403, "body": {"message": REFUSED},
                   "headers": {"content-type": "application/json", "x-amzn-errortype": "AccessDeniedException"}})
ECS = recording("ecs", "CreateGateway", {"name": "{{resource_name}}", "infrastructureRoleArn": "{{fake_role_arn}}"},
                {"status": 400, "body": {"__type": "AccessDeniedException", "message": REFUSED.rstrip(".")}},
                bindings=[{"name": "account", "kind": "env"},
                          {"name": "fake_role_arn", "kind": "input",
                           "pinned": "arn:aws:iam::111111111111:role/sim2real-probe-ecs-gwv-role"}])
EKS_WIRE = recording("eks", "CreateCluster", {"name": "n", "roleArn": "arn:aws:iam::{{account}}:role/r"},
                     {"status": 403, "body": {"message": REFUSED},
                      "headers": {"x-amzn-errortype": "<shaped-not-asserted>"}},
                     match={"mode": "golden", "overrides": [
                         {"path": "$headers.x-amzn-errortype", "policy": "shape:regex:^AccessDeniedException(:.*)?$"}]})
LAMBDA_WEB = recording("lambda-web", "CreateWebFunctionRevision",
                       {"functionName": "f", "serviceConfig": {
                           "executionRoleArn": "arn:aws:iam::{{account}}:role/r",
                           "egressNetworkConnectorArn": "arn:aws:lambda:us-east-1:111122223333:network-connector:c:1"}},
                       {"status": 403, "body": {"Message": CONNECTOR_REFUSED},
                        "headers": {"x-amzn-errortype": "AccessDeniedException"}})

SUITE = {"behavioral/eks/check_pass_role.py": EKS, "behavioral/pinpoint-sms-voice/check_destinations.py": PINPOINT,
         "behavioral/dlm/check_role.py": DLM, "behavioral/sns/check_feedback.py": SNS,
         "behavioral/cloudformation__dlm/check_stack.py": CFN, "behavioral/eks/check_formatted.py": FORMATTED,
         "behavioral/eks/check_uncompared.py": UNCOMPARED, "wire/kafka/create-replicator.json": KAFKA,
         "wire/ecs/create-gateway.json": ECS, "wire/eks/create-cluster.json": EKS_WIRE,
         "behavioral/eks/check_unrelated.py": "def run(ctx):\n    pass\n",
         "README.md": "Cross-account pass role is not allowed."}

PASSED = {
    "passing": {"action": "iam:PassRole", "serviceKey": "iam:PassedToService"},
    "namespaces": {"eks": ["eks"], "dlm": ["dlm"], "sns": ["sns"], "cloudformation": ["cloudformation"],
                   "kafka": ["kafka"], "ecs": ["ecs"], "sms-voice": ["pinpoint-sms-voice"], "scheduler": ["scheduler"]},
    "operations": {
        "eks:CreateCluster": {"roles": [{"member": "roleArn", "passedTo": "eks"}]},
        "eks:CreateNodegroup": {"roles": [{"member": "nodeRole", "passedTo": "eks"}]},
        "dlm:CreateLifecyclePolicy": {"roles": [{"member": "ExecutionRoleArn", "passedTo": "dlm"}]},
        "sns:SetTopicAttributes": {"roles": [{"member": "AttributeValue", "passedTo": "sns",
                                              "when": {"AttributeName": ["SQSFailureFeedbackRoleArn"]}}]},
        "cloudformation:CreateStack": {"roles": [{"member": "RoleARN", "passedTo": "cloudformation"}]},
        "kafka:CreateReplicator": {"roles": [{"member": "serviceExecutionRoleArn", "passedTo": "kafka"}]},
        "ecs:CreateGateway": {"roles": [{"member": "infrastructureRoleArn", "passedTo": "ecs"}]},
        "sms-voice:CreateConfigurationSetEventDestination": {"roles": [
            {"member": "EventDestination.CloudWatchLogsDestination.IamRoleArn", "passedTo": "sms-voice"}]},
        "scheduler:CreateSchedule": {"roles": [{"member": "Target.RoleArn", "passedTo": "scheduler"}]},
    },
}

CONNECTORS = {
    "action": "lambda:PassNetworkConnector",
    "namespaces": {"appsync": ["appsync"], "lambda": ["lambda-web"]},
    "operations": {
        "appsync:CreateDataSource": {"notRead": "botocore's model has no request member that names a connector"},
        "lambda:CreateWebFunctionRevision": {"connectors": [{"member": "serviceConfig.egressNetworkConnectorArn"}]},
    },
}

ACCESS_DENIED = {"type": "structure", "members": {}, "exception": True, "error": {"httpStatusCode": 403}}
MODELS = {
    "eks": {"CreateCluster": {}, "CreateNodegroup": {}, "AccessDeniedException": ACCESS_DENIED,
            "InvalidParameterException": {"type": "structure", "members": {}, "exception": True}},
    "dlm": {"CreateLifecyclePolicy": {}},
    "sns": {"SetTopicAttributes": {}, "AuthorizationErrorException": {
        "type": "structure", "members": {}, "exception": True,
        "error": {"code": "AuthorizationError", "httpStatusCode": 403, "senderFault": True}}},
    "cloudformation": {"CreateStack": {}},
    "kafka": {"CreateReplicator": {}},
    "ecs": {"CreateGateway": {}, "AccessDeniedException": {"type": "structure", "members": {}, "exception": True}},
    "pinpoint-sms-voice": {"CreateConfigurationSetEventDestination": {}},
    "scheduler": {"CreateSchedule": {}},
    "lambda-web": {"CreateWebFunctionRevision": {}, "AccessDeniedException": ACCESS_DENIED},
}

PULL_BODY = ("Measured on AWS in us-east-1.\n\n`CreateSchedule` now refuses a `Target.RoleArn` of another account. "
             "The answer is HTTP 403 `AccessDeniedException` \"Cross-account pass role is not allowed.\"\n\n"
             "- The checks of the request against the model come first.")
SCHEDULER = f.Measured(
    pull=1, code="AccessDeniedException", status=403, message=REFUSED, refuses=(f.ANOTHER_ACCOUNT,),
    measured="Measured on AWS in us-east-1.",
    answer="The answer is HTTP 403 `AccessDeniedException` \"Cross-account pass role is not allowed.\"",
    order="The checks of the request against the model come first.")
CONNECTOR_BODY = ("Recorded in us-east-1.\n\n- A connector in another account is 403 `AccessDeniedException` with "
                  "`{\"Message\":\"Cross-account pass lambda-network-connector is not allowed.\"}`. It comes after "
                  "the cross-account role and the ARN checks.")
CONNECTOR = f.Measured(
    pull=2, code="AccessDeniedException", status=403, message=CONNECTOR_REFUSED, refuses=(f.ANOTHER_ACCOUNT,),
    measured="Recorded in us-east-1.",
    answer="A connector in another account is 403 `AccessDeniedException` with "
           "`{\"Message\":\"Cross-account pass lambda-network-connector is not allowed.\"}`.",
    order="It comes after the cross-account role and the ARN checks.")
MEASURED = {"operations": {"scheduler:CreateSchedule": SCHEDULER},
            "networkConnectors": {"lambda:CreateWebFunctionRevision": CONNECTOR}}


def archive(files: dict[str, str], commit: str | None = COMMIT) -> bytes:
    """The suite's archive as GitHub serves it: one top directory, and the commit in the pax header."""
    buffer = io.BytesIO()
    headers = {"comment": commit} if commit else {}
    with tarfile.open(fileobj=buffer, mode="w:gz", format=tarfile.PAX_FORMAT, pax_headers=headers) as tar:
        for path, source in files.items():
            data = source.encode("utf-8")
            member = tarfile.TarInfo(f"suite-{COMMIT[:7]}/{path}")
            member.size = len(data)
            tar.addfile(member, io.BytesIO(data))
    return buffer.getvalue()


@pytest.fixture
def botocore(tmp_path: Path, monkeypatch) -> Path:
    """Botocore's data with MODELS, the tables of passed roles PASSED and of passed network connectors CONNECTORS, and
    the measurements MEASURED."""
    for client, shapes in MODELS.items():
        version = tmp_path / "botocore" / client / "2020-01-01"
        version.mkdir(parents=True)
        model = {"metadata": {"protocol": "json"},
                 "operations": {name: {"name": name} for name, shape in shapes.items() if not shape},
                 "shapes": {name: shape for name, shape in shapes.items() if shape}}
        (version / "service-2.json").write_text(json.dumps(model), encoding="utf-8")
    passed = tmp_path / "iam-passed-roles.json"
    passed.write_text(json.dumps(PASSED), encoding="utf-8")
    monkeypatch.setattr(f, "PASSED_ROLES", passed)
    connectors = tmp_path / "iam-passed-network-connectors.json"
    connectors.write_text(json.dumps(CONNECTORS), encoding="utf-8")
    monkeypatch.setattr(f, "PASSED_NETWORK_CONNECTORS", connectors)
    monkeypatch.setattr(f, "MEASURED", MEASURED)
    return tmp_path / "botocore"


def fetch(url: str, body: str = PULL_BODY) -> str:
    bodies = {f.PULL.format(1): body, f.PULL.format(2): CONNECTOR_BODY}
    assert url in bodies, url
    return json.dumps({"body": bodies[url]})


def built(botocore: Path, files: dict[str, str] = SUITE, body: str = PULL_BODY) -> dict:
    payload = archive(files)
    return f.build(f.read_all(lambda url: fetch(url, body), lambda url: payload, botocore))


def test_the_words_of_the_passing_action_are_what_a_refusal_is_read_by():
    saying = f.words("iam:PassRole")
    assert saying.search(REFUSED) and saying.search("a cross-account PASS  ROLE")
    assert not saying.search("the passed role") and not saying.search("passrole")


def test_the_words_of_a_passing_action_may_be_hyphenated_and_led_by_its_namespace():
    saying = f.words("lambda:PassNetworkConnector")
    assert saying.search(CONNECTOR_REFUSED) and saying.search("may not pass network connector")
    assert not saying.search(REFUSED) and not saying.search("pass s3-network-connector")
    assert not f.words("iam:PassRole").search(CONNECTOR_REFUSED)


def test_each_operation_records_its_answer_and_the_values_it_refuses(botocore):
    operations = built(botocore)["operations"]
    assert operations["eks:CreateCluster"] == {
        "code": "AccessDeniedException", "status": 403, "message": REFUSED,
        "refuses": [f.ANOTHER_ACCOUNT, f.NOT_AN_ARN],
        "evidence": ["behavioral/eks/check_pass_role.py", "wire/eks/create-cluster.json"]}
    assert operations["eks:CreateNodegroup"]["refuses"] == [f.ANOTHER_ACCOUNT]


def test_a_message_held_in_a_dict_is_read_for_the_role_its_destination_nests(botocore):
    assert built(botocore)["operations"]["sms-voice:CreateConfigurationSetEventDestination"] == {
        "code": "AccessDeniedException", "status": None, "message": REFUSED, "refuses": [f.ANOTHER_ACCOUNT],
        "evidence": ["behavioral/pinpoint-sms-voice/check_destinations.py"]}


def test_a_call_in_a_function_passed_by_name_with_an_error_its_model_lacks_is_read(botocore):
    assert built(botocore)["operations"]["dlm:CreateLifecyclePolicy"] == {
        "code": "AccessDeniedException", "status": None, "message": REFUSED, "refuses": [f.ANOTHER_ACCOUNT],
        "evidence": ["behavioral/dlm/check_role.py"]}


def test_an_account_a_conditional_picks_is_another_and_a_role_needs_the_attribute_naming_one(botocore):
    read = built(botocore)
    assert read["operations"]["sns:SetTopicAttributes"] == {
        "code": "AuthorizationError", "status": 403, "message": REFUSED, "refuses": [f.ANOTHER_ACCOUNT],
        "evidence": ["behavioral/sns/check_feedback.py"]}
    assert {"check": "behavioral/sns/check_feedback.py", "api": "sns", "method": "set_topic_attributes",
            "message": REFUSED} in read["unread"]


def test_a_call_naming_no_role_is_unread(botocore):
    assert built(botocore)["unread"][0] == {
        "check": "behavioral/cloudformation__dlm/check_stack.py", "api": "cloudformation", "method": "create_stack",
        "message": "Cross-account pass role is not allowed. (Service: Dlm, Status Code: 403)"}


def test_a_value_formatted_in_whole_is_not_read(botocore):
    files = {"behavioral/eks/check_formatted.py": FORMATTED}
    assert built(botocore, files)["operations"]["eks:CreateNodegroup"]["refuses"] == []


def test_a_message_only_looked_for_in_an_answer_is_no_refusal(botocore):
    files = {"behavioral/eks/check_uncompared.py": UNCOMPARED, "behavioral/dlm/check_role.py": DLM}
    assert list(built(botocore, files)["operations"]) == ["dlm:CreateLifecyclePolicy", "scheduler:CreateSchedule"]


def test_a_recording_gives_its_code_status_and_message_and_a_pinned_value(botocore):
    operations = built(botocore)["operations"]
    assert operations["ecs:CreateGateway"] == {
        "code": "AccessDeniedException", "status": 400, "message": REFUSED.rstrip("."),
        "refuses": [f.ANOTHER_ACCOUNT], "evidence": ["wire/ecs/create-gateway.json"]}
    assert operations["kafka:CreateReplicator"]["refuses"] == [f.NOT_AN_ARN]


def test_a_measured_refusal_carries_the_order_its_pull_request_gives(botocore):
    assert built(botocore)["operations"]["scheduler:CreateSchedule"] == {
        "code": "AccessDeniedException", "status": 403, "message": REFUSED, "refuses": [f.ANOTHER_ACCOUNT],
        "order": "The checks of the request against the model come first.",
        "evidence": ["Measured on AWS in us-east-1. The answer is HTTP 403 `AccessDeniedException` \"Cross-account "
                     "pass role is not allowed.\" The checks of the request against the model come first. "
                     "https://github.com/floci-io/floci/pull/1"]}


def test_a_measurement_its_pull_request_does_not_say_is_refused(botocore):
    with pytest.raises(ValueError, match="does not say"):
        built(botocore, body=PULL_BODY.replace("come first", "come last"))


def test_a_measurement_of_an_operation_passing_no_role_is_refused(botocore, monkeypatch):
    monkeypatch.setattr(f, "MEASURED", {"operations": {"scheduler:DeleteSchedule": SCHEDULER}})
    with pytest.raises(ValueError, match="does not list"):
        built(botocore)


def test_a_measured_connector_refusal_goes_under_the_network_connectors(botocore):
    read = built(botocore)
    assert read["networkConnectors"] == {"lambda:CreateWebFunctionRevision": {
        "code": "AccessDeniedException", "status": 403, "message": CONNECTOR_REFUSED, "refuses": [f.ANOTHER_ACCOUNT],
        "order": "It comes after the cross-account role and the ARN checks.",
        "evidence": ["Recorded in us-east-1. A connector in another account is 403 `AccessDeniedException` with "
                     "`{\"Message\":\"Cross-account pass lambda-network-connector is not allowed.\"}`. It comes "
                     "after the cross-account role and the ARN checks. https://github.com/floci-io/floci/pull/2"]}}
    assert "lambda:CreateWebFunctionRevision" not in read["operations"]


def test_a_connector_refusal_the_suite_records_is_read_from_the_connector_member(botocore):
    files = dict(SUITE, **{"wire/lambda-web/create-revision.json": LAMBDA_WEB})
    entry = built(botocore, files)["networkConnectors"]["lambda:CreateWebFunctionRevision"]
    assert entry["refuses"] == [f.ANOTHER_ACCOUNT]
    assert entry["evidence"][0] == "wire/lambda-web/create-revision.json"


def test_a_measured_connector_of_an_operation_its_table_does_not_read_is_refused(botocore, monkeypatch):
    monkeypatch.setattr(f, "MEASURED", {"networkConnectors": {"appsync:CreateDataSource": CONNECTOR}})
    with pytest.raises(ValueError, match="does not list"):
        built(botocore)


def test_a_measured_message_not_saying_its_tables_action_is_refused(botocore, monkeypatch):
    monkeypatch.setattr(f, "MEASURED", {"networkConnectors": {"lambda:CreateWebFunctionRevision": CONNECTOR._replace(
        message=REFUSED)}})
    with pytest.raises(ValueError, match="does not say lambda:PassNetworkConnector in words"):
        built(botocore)


def test_a_measurement_the_suite_contradicts_is_refused(botocore, monkeypatch):
    monkeypatch.setattr(f, "MEASURED", {"operations": {"eks:CreateCluster": SCHEDULER._replace(
        code="ValidationException", answer=SCHEDULER.answer.replace("AccessDeniedException", "ValidationException"))}})
    body = PULL_BODY.replace("AccessDeniedException", "ValidationException")
    with pytest.raises(ValueError, match="the suite"):
        built(botocore, body=body)


def test_refusals_of_one_operation_disagreeing_stop_the_build(botocore):
    files = {"wire/kafka/a.json": KAFKA, "wire/kafka/b.json": KAFKA.replace("\"status\": 403", "\"status\": 400")}
    with pytest.raises(ValueError, match="kafka:CreateReplicator answers"):
        built(botocore, files)


def test_a_check_comparing_the_answer_with_two_codes_stops_the_build(botocore):
    files = {"behavioral/eks/check_two.py": EKS.replace('assert code != "InvalidParameterException" or msg',
                                                         'assert code == "InvalidParameterException" or msg')
             .replace("positive_calls.items()", "pass_role_calls.items()")}
    with pytest.raises(ValueError, match="error code, not one"):
        built(botocore, files)


def test_an_archive_naming_no_commit_stops_the_build(botocore):
    payload = archive(SUITE, commit=None)
    with pytest.raises(ValueError, match="names no commit"):
        f.read_all(fetch, lambda url: payload, botocore)


def test_a_suite_recording_no_refusal_stops_the_build(botocore):
    with pytest.raises(ValueError, match="records no refusal"):
        built(botocore, {"behavioral/eks/check_unrelated.py": "def run(ctx):\n    pass\n"})


def test_verify_compares_the_operations_and_not_the_commit(botocore, tmp_path, monkeypatch):
    output = tmp_path / "cross-account-pass-role.json"
    monkeypatch.setattr(f, "OUTPUT", output)
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "resolve_botocore_data", lambda explicit: (botocore, "botocore (test)"))
    assert f.main([], fetch=fetch, fetch_archive=lambda url: archive(SUITE)) == 0
    assert f.main(["--verify"], fetch=fetch, fetch_archive=lambda url: archive(SUITE, commit="e" * 40)) == 0
    changed = dict(SUITE, **{"wire/kafka/create-replicator.json": KAFKA.replace("not-an-iam-role-arn",
                                                                                "arn:aws:iam::111122223333:role/r")})
    assert f.main(["--verify"], fetch=fetch, fetch_archive=lambda url: archive(changed)) == 1


def test_the_vendored_file_holds_what_eks_scheduler_and_lambda_web_answer():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    operations = vendored["operations"]
    assert operations["eks:CreateCluster"]["refuses"] == [f.ANOTHER_ACCOUNT, f.NOT_AN_ARN]
    assert operations["eks:CreateCluster"]["message"] == REFUSED
    assert operations["scheduler:CreateSchedule"]["order"] == "The checks of the request against the model come first."
    assert all(operation in json.loads(f.PASSED_ROLES.read_text(encoding="utf-8"))["operations"]
               for operation in operations)
    connectors = vendored["networkConnectors"]
    assert connectors["lambda:CreateWebFunctionRevision"]["message"] == CONNECTOR_REFUSED
    assert connectors["lambda:CreateWebFunctionRevision"]["order"].startswith("It comes after the cross-account role")
    assert all("connectors" in json.loads(f.PASSED_NETWORK_CONNECTORS.read_text(encoding="utf-8"))["operations"][each]
               for each in connectors)
