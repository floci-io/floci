#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/eventbridgev2-universal-targets.json from botocore's models.

An EventBridge V2 subscriber can target `arn:aws:events:::aws-sdk:<service>:<apiAction>`. CreateSubscriber looks the
pair up in the index of AWS SDK actions Step Functions uses for its `aws-sdk:` integrations: the service must be one
the Step Functions Developer Guide lists, and the action must not be one it lists as unsupported. A fixed JSON Input
must carry each member the action's request requires, named as the Java SDK v2 names it.

A service's name is its model's `metadata.serviceId` with every character that is not a letter or a digit dropped,
lower-cased, a leading `amazon` or `aws` dropped, and a trailing `service` dropped when something is left. An action's
name is its operation's with the first letter lower-cased.

A required member has the name the AWS SDK for Java gives it. The first letter is upper-cased, and of the capitals that
open a name only the first and the one that starts the next word are kept. A name that is a word of Java or a method of
every SDK class ends in `Value`, and `RENAMED` gives the members a service's SDK renames. The members are in the order
of the input shape's `required` list. A payload the SDK streams is added at the end where the model does not require it.

The document also gives each service's IAM namespace, its model's signing name (`signingName`, else `endpointPrefix`)
through the `scopeNamespaces` of src/main/resources/aws/iam-authorized-actions.json, and what the service answers a
caller its policy refuses: the code and status of the model's AccessDenied, AccessDeniedException or AuthorizationError
exception, else the code `MEASURED_CODES` gives, and how its message writes the action where `MEASURED_SPELLINGS` says.

The services and unsupported operations are read from tools/aws/sources/stepfunctions-sdk-integrations.json. The
`templatedTargets` member gives, for the IAM namespace of each templated target of EventBridge Scheduler, the
`<service>:<action>` of its operation, read from tools/aws/sources/scheduler-templated-targets.json: the operation is
resolved to the one model that has an operation of that name, else the one named as the page names the service or as the
first path segment of the operation's link does. The `templatedParameters` member gives, for each of those namespaces
where the page lists the parameters member of the schedule's Target a row's settings are in, that member's row, so a
namespace of several rows, EventBridge's, is told apart by the member the schedule carries; a namespace whose members
are not distinct is refused. The `deadLetter` member is the `<service>:<action>` the Scheduler guide's dead-letter queue
page allows the execution role, resolved as an operation is, to the one service of the IAM namespace that has it. The
`unsupportedPrefixes` member lists the prefixes of the actions neither service accepts as a universal target, read from
tools/aws/sources/scheduler-unsupported-actions.json. The `schedulerUnsupported` member gives how EventBridge
Scheduler's refusal writes each action, and each whole service, `MEASURED_SCHEDULER_UNSUPPORTED` says it refuses with no
such prefix. The models are botocore's `<model>/<apiVersion>/service-2.json` (Apache-2.0,
https://github.com/boto/botocore), the latest API version of each. They are located, in order, at `--botocore-data`, the
`local/aws/botocore` checkout, then the installed `botocore` package, which `requirements.txt` pins so CI regenerates
the same bytes.

Run from anywhere in the repo:
    python3 tools/aws/regen_eventbridgev2_universal_targets.py            # rewrite the vendored file in place
    python3 tools/aws/regen_eventbridgev2_universal_targets.py --check    # exit 1 when the vendored file is stale
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

from regen_partitions import latest_version, resolve_botocore_data, strip_source
from regen_query_services import load_model
from regen_rest_routes import access_denied_error
from vendored_sources import member_lines

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/eventbridgev2-universal-targets.json"
SOURCE = REPO_ROOT / "tools/aws/sources/stepfunctions-sdk-integrations.json"
TEMPLATED_SOURCE = REPO_ROOT / "tools/aws/sources/scheduler-templated-targets.json"
UNSUPPORTED_SOURCE = REPO_ROOT / "tools/aws/sources/scheduler-unsupported-actions.json"
IAM_ACTIONS = REPO_ROOT / "src/main/resources/aws/iam-authorized-actions.json"

# ---------------------------------------------------------------------------------------------------------------------
# MEASURED: what a service answers a caller its policy refuses, where its botocore model does not say.
#
# An entry is admitted only when it is needed and cited. Needed: a code is refused for a service whose model has an
# exception shape of the code (AccessDenied, AccessDeniedException, AuthorizationError), which the generator reads;
# a status is refused when it is the 400 a measured code gets; a spelling is refused when the plain
# `namespace:Operation` form is what the service writes, and for a service with no code. Cited: the evidence holds an
# https:// link to the measurement.
# ---------------------------------------------------------------------------------------------------------------------
_DLQ_EVIDENCE = (
    "the ERROR_CODE of EventBridge Scheduler's dead-letter queue message, measured on 2026-12-19 in us-east-1 with a "
    "role allowed only to send to that queue, https://github.com/floci-io/floci/pull/11577 ({}")
MEASURED_CODES = {
    "sqs": ("AccessDenied", _DLQ_EVIDENCE.format("sqs:sendMessage target)")),
    "cloudwatch": ("AccessDenied", _DLQ_EVIDENCE.format(
        "cloudwatch:deleteAlarms target, PutMetricData was not sent because it stores data that cannot be deleted)")),
    "lambda": ("AccessDeniedException", _DLQ_EVIDENCE.format("lambda:invoke target)")),
    "sfn": ("AccessDeniedException", _DLQ_EVIDENCE.format("sfn:startExecution target)")),
    "batch": ("AccessDeniedException", _DLQ_EVIDENCE.format("batch:tagResource target)")),
    "fis": ("AccessDeniedException", _DLQ_EVIDENCE.format("fis:tagResource and fis:startExperiment targets)")),
    "redshiftdata": ("AccessDeniedException", _DLQ_EVIDENCE.format("redshiftdata:executeStatement target)")),
    "firehose": ("AccessDeniedException", (
        "the ERROR_CODE of EventBridge Scheduler's dead-letter queue message, measured on 2026-12-27 in us-east-1 with a "
        "role not allowed firehose:PutRecord, https://github.com/floci-io/floci/pull/12357 (Firehose stream target)")),
}
MEASURED_STATUSES = {
    "sqs": (403, (
        "8 JSON actions called as a role without policies, measured on 2026-12-28 in us-east-1, "
        "https://github.com/floci-io/floci/pull/12857")),
}
MEASURED_SPELLINGS = {
    "sns": ("SNS:TagResource", _DLQ_EVIDENCE.format("sns:tagResource target, and SNS:Publish for sns:publish)")),
    "sqs": ("sqs:sendmessage", _DLQ_EVIDENCE.format("sqs:sendMessage target)")),
}

# ---------------------------------------------------------------------------------------------------------------------
# MEASURED: an action, or a whole service, EventBridge Scheduler refuses as a universal target that no prefix of its
# guide covers, with what the refusal says is not supported. An entry is admitted only when the action or the service is
# generated, no prefix covers it and the evidence holds an https:// link to the measurement.
# ---------------------------------------------------------------------------------------------------------------------
MEASURED_SCHEDULER_UNSUPPORTED = {
    "scheduler": ("aws-sdk:scheduler service", (
        'CreateSchedule answered ValidationException "Invalid RequestJson provided. Reason aws-sdk:scheduler service is '
        'not supported." on 2026-12-28 in us-east-1, https://github.com/floci-io/floci/pull/12622')),
    "sfn:startSyncExecution": ("StartSyncExecution API", (
        'CreateSchedule answered ValidationException "Invalid RequestJson provided. Reason StartSyncExecution API is '
        'not supported." on 2026-12-25 in us-east-1, https://github.com/floci-io/floci/pull/12249')),
}

# ---------------------------------------------------------------------------------------------------------------------
# MEASURED: a service whose error text in the AWS SDK for Java ends with an Extended Request ID, the x-amz-id-2 header
# of its response, which no model names. An entry is admitted only when the service is generated and the evidence holds
# an https:// link to the measurement.
# ---------------------------------------------------------------------------------------------------------------------
_EXTENDED_EVIDENCE = (
    "the errorMessage of EventBridge V2's dead-letter queue message, measured on 2026-12-28 in us-east-1 with 19 "
    "services, https://github.com/floci-io/floci/pull/13146 ({})")
MEASURED_EXTENDED_REQUEST_IDS = {
    "kinesis": _EXTENDED_EVIDENCE.format("kinesis:putRecord"),
    "s3": _EXTENDED_EVIDENCE.format("s3:deleteBucket"),
    "s3control": _EXTENDED_EVIDENCE.format("s3control:deleteAccessPoint"),
}

# ---------------------------------------------------------------------------------------------------------------------
# The error codes the AWS SDK for Java takes for a throttled call whatever their status, THROTTLING_ERROR_CODES of
# https://github.com/aws/aws-sdk-java-v2/blob/2.59.7/core/aws-core/src/main/java/software/amazon/awssdk/awscore/internal/AwsErrorCode.java
# EventBridge V2 records such an error as THROTTLING. SdkActionCallerTest compares them with the SDK Floci tests with.
# ---------------------------------------------------------------------------------------------------------------------
THROTTLING_CODES = (
    "Throttling ThrottlingException ThrottledException ProvisionedThroughputExceededException SlowDown "
    "TooManyRequestsException RequestLimitExceeded BandwidthLimitExceeded RequestThrottled RequestThrottledException "
    "EC2ThrottledException TransactionInProgressException").split()


def bare(name: str) -> str:
    """The name of a service without the vendor in front of it and `service` behind it."""
    for prefix in ("amazon", "aws"):
        if name.lower().startswith(prefix) and len(name) > len(prefix):
            name = name[len(prefix):]
            break
    if name.lower().endswith("service") and len(name) > len("service"):
        name = name[:-len("service")]
    return name


# ---------------------------------------------------------------------------------------------------------------------
# The names the AWS SDK for Java gives members, which both services use. A name that is a word of Java or a method every
# SDK class has ends in `Value`, as DefaultNamingStrategy of aws-sdk-java-v2 says. RENAMED holds the members of
# requests that the `customization.config` of a service renames, in
# https://github.com/aws/aws-sdk-java-v2/tree/master/services/<service>/src/main/resources/codegen-resources
# S3 is left out. Its copy requests rename Bucket and Key to DestinationBucket and DestinationKey but keep the old names
# as deprecated, and AWS still asks for the old ones.
# ---------------------------------------------------------------------------------------------------------------------
RESERVED_WORDS = frozenset(
    "abstract assert boolean break byte case catch char class const continue default do double else enum extends false "
    "final finally float for goto if implements import instanceof int interface long native new null package private "
    "protected public return short static strictfp super switch synchronized this throw throws transient true try void "
    "volatile while".split())
RESERVED_METHODS = frozenset(
    "equals finalize getClass hashCode notify notifyAll toString wait builder sdkFields toBuilder "
    "overrideConfiguration sdkHttpResponse".split())
RENAMED = {
    ("cloudformation", "ListStacksInput", "StackStatusFilter"): "StackStatusFilters",
    ("cloudsearchdomain", "SearchRequest", "return"): "ReturnValues",
    ("cognitoidentityprovider", "AccountTakeoverActionType", "Notify"): "SendNotification",
    ("dynamodb", "AttributeValue", "NULL"): "Nul",
    ("snowball", "Notification", "NotifyAll"): "NotifyAllJobStates",
    ("sns", "AddPermissionInput", "AWSAccountId"): "AwsAccountIds",
    ("sns", "AddPermissionInput", "ActionName"): "ActionNames",
}


def service_name(service_id: str) -> str:
    """The name Step Functions gives a service in `aws-sdk:<service>:<apiAction>`, from its model's `serviceId`."""
    return bare(re.sub(r"[^A-Za-z0-9]", "", service_id).lower())


def action_name(operation: str) -> str:
    return operation[:1].lower() + operation[1:]


def member_name(model: dict, shape: str, member: str) -> str:
    """The name the AWS SDK for Java gives a member of a shape: capitals that open the name are lowered up to the one
    that starts the next word, and the first letter is raised. `AWSAccountIds` is `AwsAccountIds`."""
    renamed = RENAMED.get((service_name(model["metadata"].get("serviceId", "")), shape, member))
    if renamed is not None:
        return renamed
    fluent = member[:1].lower() + member[1:]
    if member.lower() in RESERVED_WORDS or fluent in RESERVED_METHODS \
            or fluent == "type" and model["shapes"][shape].get("union"):
        member += "Value"
    capitals = len(member) - len(member.lstrip("ABCDEFGHIJKLMNOPQRSTUVWXYZ"))
    lowered = capitals - 1 if capitals < len(member) and member[capitals].islower() else capitals
    if lowered < 1:
        return member[:1].upper() + member[1:]
    return member[0] + member[1:lowered].lower() + member[lowered:]


def required_members(model: dict, operation: dict) -> list[str]:
    """The members a request needs. AWS adds a payload the SDK streams, required or not, after the required ones."""
    name = operation.get("input", {}).get("shape")
    if name is None:
        return []
    shape = model["shapes"][name]
    required = list(shape.get("required", []))
    payload = shape.get("payload")
    if payload is not None and payload not in required and streamed(model, shape["members"][payload]):
        required.append(payload)
    return [member_name(model, name, member) for member in required]


def streamed(model: dict, member: dict) -> bool:
    return bool(member.get("streaming") or model["shapes"][member["shape"]].get("streaming"))


def load_models(data: Path) -> dict[str, dict]:
    """The latest model of each botocore service, by the name Step Functions gives it. Two models with one name are
    refused, unless they are the same model (botocore's sms-voice is its pinpoint-sms-voice), when the first is kept."""
    models: dict[str, dict] = {}
    owners: dict[str, str] = {}
    clashes = []
    for directory in sorted(path for path in data.iterdir() if path.is_dir()):
        version = latest_version(directory)
        if version is None:
            continue
        model = load_model(version)
        name = service_name(model["metadata"]["serviceId"])
        if name in owners:
            if model != models[name]:
                clashes.append(f"{name}: {owners[name]} and {directory.name}")
            else:
                print(f"note: {directory.name} is the same model as {owners[name]}, so it is read once")
            continue
        owners[name] = directory.name
        models[name] = model
    if clashes:
        raise SystemExit("error: botocore models map to one service name: " + "; ".join(clashes))
    return models


def sdk_name(name: str) -> str:
    """The class name the AWS SDK for Java makes of a service id or an operation: each word with only its first letter
    raised. `ModifyDBInstance` is `ModifyDbInstance` and `DynamoDB` is `DynamoDb`."""
    spaced = re.sub(r"[^A-Za-z0-9]+", " ", name)
    spaced = re.sub(r"([^a-z]{2,})v([0-9]+)", r"\1 v\2 ", spaced)
    spaced = re.sub(r"([^A-Z]{2,})V([0-9]+)", r"\1 V\2 ", spaced)
    spaced = re.sub(r"(?<=[a-z])(?=[A-Z][a-zA-Z0-9])", " ", spaced)
    spaced = re.sub(r"([A-Z]+)([A-Z][a-z])", r"\1 \2", spaced)
    spaced = re.sub(r"([0-9])([a-zA-Z])", r"\1 \2", spaced)
    return "".join(word.capitalize() for word in spaced.split())


def namespace_of(model: dict, scope_namespaces: dict[str, str]) -> str:
    """The IAM namespace of a model's service: its signing name, through the table the IAM checks read."""
    metadata = model["metadata"]
    signing = metadata.get("signingName") or metadata["endpointPrefix"]
    return scope_namespaces.get(signing, signing)


def spelling_of(name: str, namespace: str, written: str) -> str:
    """How a service writes an action in its access denied message, from the measured text."""
    prefix, _, _ = written.partition(":")
    if prefix == namespace.upper() and prefix != namespace:
        return "upper-namespace"
    if prefix == namespace and written == written.lower():
        return "lower"
    raise SystemExit(f"error: the measured spelling {written!r} of {name} is neither the upper-cased namespace "
                     f"{namespace.upper()!r} nor all lower case, and the plain form needs no entry")


def require_cited(kind: str, name: str, evidence: str) -> None:
    if "https://" not in evidence:
        raise SystemExit(f"error: the measured {kind} of {name} cites no https:// link")


def access_denied(models: dict[str, dict], namespaces: dict[str, str], measured_codes: dict[str, tuple[str, str]],
                  measured_statuses: dict[str, tuple[int, str]],
                  measured_spellings: dict[str, tuple[str, str]]) -> dict[str, dict]:
    """What each service answers a refused caller: the model's exception, else the measured code and status, then the
    measured spelling of the action."""
    result: dict[str, dict] = {}
    for name in sorted(namespaces):
        modeled = access_denied_error(models[name])
        if modeled is not None:
            result[name] = modeled
    for name, (code, evidence) in sorted(measured_codes.items()):
        if name not in namespaces:
            raise SystemExit(f"error: the measured code of {name} is for a service that is not generated")
        if name in result:
            raise SystemExit(f"error: the measured code of {name} is not needed, its model has {result[name]['code']}")
        require_cited("code", name, evidence)
        result[name] = {"code": code, "status": 400}
    for name, (status, evidence) in sorted(measured_statuses.items()):
        if name not in measured_codes:
            raise SystemExit(f"error: the measured status of {name} is for a service with no measured code")
        if status == 400:
            raise SystemExit(f"error: the measured status of {name} is not needed, it is 400")
        require_cited("status", name, evidence)
        result[name]["status"] = status
    for name, (written, evidence) in sorted(measured_spellings.items()):
        if name not in result:
            raise SystemExit(f"error: the measured spelling of {name} is for a service with no access denied code")
        require_cited("spelling", name, evidence)
        result[name]["spelling"] = spelling_of(name, namespaces[name], written)
    return dict(sorted(result.items()))


def scheduler_unsupported(services: dict[str, dict], prefixes: list[str],
                          measured: dict[str, tuple[str, str]]) -> dict[str, str]:
    """How EventBridge Scheduler's refusal writes each action or service it was measured to refuse without a prefix."""
    result: dict[str, str] = {}
    for target, (written, evidence) in sorted(measured.items()):
        service, separator, action = target.partition(":")
        if service not in services or separator and action not in services[service]:
            raise SystemExit(f"error: the measured unsupported action {target} is not generated")
        if any(action.startswith(prefix) for prefix in prefixes):
            raise SystemExit(f"error: the measured unsupported action {target} is not needed, a prefix covers it")
        require_cited("unsupported action", target, evidence)
        result[target] = written
    return result


def extended_request_ids(services: dict[str, dict], measured: dict[str, str]) -> list[str]:
    for name, evidence in measured.items():
        if name not in services:
            raise SystemExit(f"error: the measured extended request id of {name} is for a service that is not generated")
        require_cited("extended request id", name, evidence)
    return sorted(measured)


def resolve_templated(models: dict[str, dict], templated: dict,
                      scope_namespaces: dict[str, str]) -> tuple[dict[str, list[str]], dict[str, dict[str, str]],
                                                                 list[str]]:
    """The `<service>:<action>` of each operation of each templated target, by the IAM namespace of the target's ARN,
    which is the namespace of the operation's service; for a namespace the page lists parameters members for, each
    member's `<service>:<action>`; and a note for each operation resolved or left out. An operation no single model is
    found for is left out. A parameters member listed for two operations of a namespace is refused."""
    resolved: dict[str, list[str]] = {}
    by_member: dict[str, dict[str, str]] = {}
    notes: list[str] = []
    for target in templated["targets"]:
        members = target.get("parameters", [])
        for index, (operation, link) in enumerate(zip(target["operations"], target["references"])):
            owners = sorted(name for name, model in models.items() if operation in model["operations"])
            if len(owners) > 1:
                segment = link.removeprefix("https://docs.aws.amazon.com/").split("/")[0]
                preferred = {service_name(target["service"]), service_name(segment)}
                owners = [name for name in owners if name in preferred]
            if len(owners) != 1:
                notes.append(f"note: the templated target {target['service']} {operation} resolves to "
                             f"{len(owners)} models, so it is left out")
                continue
            namespace = namespace_of(models[owners[0]], scope_namespaces)
            entry = f"{owners[0]}:{action_name(operation)}"
            resolved.setdefault(namespace, []).append(entry)
            member = members[index] if index < len(members) else None
            if member is not None:
                if member in by_member.get(namespace, {}):
                    raise SystemExit(f"error: the parameters member {member} is listed for two templated targets of "
                                     f"{namespace}, {by_member[namespace][member]} and {entry}")
                by_member.setdefault(namespace, {})[member] = entry
            notes.append(f"note: the templated target {target['service']} {operation} is {entry}"
                         + (f", through {member}" if member else ""))
    for namespace, entries in resolved.items():
        if len(entries) > 1 and sorted(by_member.get(namespace, {}).values()) != sorted(entries):
            raise SystemExit(f"error: the templated targets of {namespace}, {', '.join(entries)}, are not each told "
                             f"apart by a parameters member of the page")
    return dict(sorted(resolved.items())), dict(sorted(by_member.items())), notes


def resolve_dead_letter(models: dict[str, dict], templated: dict, scope_namespaces: dict[str, str]) -> str:
    """The `<service>:<action>` of the one action the dead-letter queue page allows the execution role, by the name
    Step Functions gives its service: the one service of the action's IAM namespace that has the operation."""
    actions = templated["deadLetter"]["actions"]
    if len(actions) != 1:
        raise SystemExit(f"error: the dead-letter queue page allows {len(actions)} actions, not one: {actions}")
    namespace, _, operation = actions[0].partition(":")
    owners = sorted(name for name, model in models.items()
                    if namespace_of(model, scope_namespaces) == namespace and operation in model["operations"])
    if len(owners) != 1:
        raise SystemExit(f"error: the dead-letter queue action {actions[0]} resolves to {len(owners)} services")
    return f"{owners[0]}:{action_name(operation)}"


def build(models: dict[str, dict], source: dict, provenance: str, scope_namespaces: dict[str, str],
          measured_codes: dict[str, tuple[str, str]], measured_statuses: dict[str, tuple[int, str]],
          measured_spellings: dict[str, tuple[str, str]], templated: dict[str, list[str]],
          unsupported_prefixes: list[str], measured_unsupported: dict[str, tuple[str, str]],
          parameters: dict[str, dict[str, str]], dead_letter: str, measured_extended: dict[str, str]) -> dict:
    """The vendored document from each service's model, by the name Step Functions gives it, and the source read from
    the Step Functions Developer Guide."""
    unsupported = source["unsupportedOperations"]
    services = {}
    for name in sorted(source["services"]):
        model = models.get(name)
        if model is None:
            continue
        skipped = set(unsupported.get(name, []))
        services[name] = {action_name(operation): required_members(model, definition)
                          for operation, definition in sorted(model["operations"].items())
                          if operation not in skipped}
    namespaces = {name: namespace_of(models[name], scope_namespaces) for name in services}
    return {
        "_source": {
            "generator": "tools/aws/regen_eventbridgev2_universal_targets.py",
            "botocore": provenance,
            "stepFunctions": str(SOURCE.relative_to(REPO_ROOT)),
            "iamAuthorizedActions": str(IAM_ACTIONS.relative_to(REPO_ROOT)),
            "schedulerTemplatedTargets": str(TEMPLATED_SOURCE.relative_to(REPO_ROOT)),
            "schedulerUnsupportedActions": str(UNSUPPORTED_SOURCE.relative_to(REPO_ROOT)),
        },
        "unsupportedPrefixes": unsupported_prefixes,
        "schedulerUnsupported": scheduler_unsupported(services, unsupported_prefixes, measured_unsupported),
        "services": services,
        "sdkNames": {name: bare(sdk_name(models[name]["metadata"]["serviceId"])) for name in services},
        "extendedRequestIds": extended_request_ids(services, measured_extended),
        "throttlingCodes": THROTTLING_CODES,
        "namespaces": namespaces,
        "accessDenied": access_denied(models, namespaces, measured_codes, measured_statuses, measured_spellings),
        "templatedTargets": templated,
        "templatedParameters": parameters,
        "deadLetter": dead_letter,
    }


def missing(models: dict[str, dict], source: dict) -> list[str]:
    """The services the Step Functions page lists that no botocore model gives."""
    return sorted(set(source["services"]) - set(models))


def render(doc: dict) -> str:
    lines = ["{", " " + json.dumps("_source") + ": " + json.dumps(doc["_source"]) + ",",
             " " + json.dumps("unsupportedPrefixes") + ": " + json.dumps(doc["unsupportedPrefixes"]) + ",",
             " " + json.dumps("schedulerUnsupported") + ": " + json.dumps(doc["schedulerUnsupported"]) + ",",
             ' "services": {']
    services = doc["services"]
    for index, (name, actions) in enumerate(services.items()):
        lines.append(f"  {json.dumps(name)}: {{")
        lines += member_lines(actions, "   ")
        lines.append("  }" + ("," if index < len(services) - 1 else ""))
    lines.append(" },")
    for key in ("extendedRequestIds", "throttlingCodes"):
        lines.append(" " + json.dumps(key) + ": " + json.dumps(doc[key]) + ",")
    for key in ("sdkNames", "namespaces", "accessDenied", "templatedTargets", "templatedParameters"):
        entries = [f"  {json.dumps(name)}: {json.dumps(value, sort_keys=True)}" for name, value in doc[key].items()]
        lines.append(f" {json.dumps(key)}: {{")
        lines.append(",\n".join(entries))
        lines.append(" },")
    lines.append(" " + json.dumps("deadLetter") + ": " + json.dumps(doc["deadLetter"]))
    lines.append("}")
    return "\n".join(lines) + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--check", action="store_true", help="exit 1 when the vendored file differs from a fresh generation")
    parser.add_argument("--botocore-data", type=Path, help="botocore data directory")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)

    data, provenance = resolve_botocore_data(args.botocore_data)
    source = json.loads(SOURCE.read_text(encoding="utf-8"))
    models = load_models(data)
    for name in missing(models, source):
        print(f"note: no botocore model for the Step Functions service {name}")
    scope_namespaces = json.loads(IAM_ACTIONS.read_text(encoding="utf-8"))["scopeNamespaces"]
    scheduler = json.loads(TEMPLATED_SOURCE.read_text(encoding="utf-8"))
    templated, parameters, notes = resolve_templated(models, scheduler, scope_namespaces)
    for note in notes:
        print(note)
    dead_letter = resolve_dead_letter(models, scheduler, scope_namespaces)
    fresh = render(build(models, source, provenance, scope_namespaces, MEASURED_CODES, MEASURED_STATUSES,
                         MEASURED_SPELLINGS, templated,
                         json.loads(UNSUPPORTED_SOURCE.read_text(encoding="utf-8"))["prefixes"],
                         MEASURED_SCHEDULER_UNSUPPORTED, parameters, dead_letter, MEASURED_EXTENDED_REQUEST_IDS))

    if args.check:
        current = args.output.read_text(encoding="utf-8") if args.output.exists() else ""
        if strip_source(current) != strip_source(fresh):
            print(f"{args.output} is stale (generated from {provenance}).", file=sys.stderr)
            return 1
        return 0

    args.output.write_text(fresh, encoding="utf-8")
    shown = args.output.relative_to(REPO_ROOT) if args.output.is_relative_to(REPO_ROOT) else args.output
    print(f"wrote {shown} from {provenance}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
