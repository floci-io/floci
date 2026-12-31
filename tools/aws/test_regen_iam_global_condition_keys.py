#!/usr/bin/env python3
"""Tests for regen_iam_global_condition_keys.py."""
from __future__ import annotations

import json
import re

import pytest

import regen_iam_global_condition_keys as r

VPC_EXAMPLE = "arn:aws:ec2:us-east-1:123456789012:vpc/vpc-0e9801d129EXAMPLE"
FORMATS = {"ec2": {"subnet": "arn:${Partition}:ec2:${Region}:${Account}:subnet/${SubnetId}",
                   "vpc": "arn:${Partition}:ec2:${Region}:${Account}:vpc/${VpcId}"},
           "s3": {"bucket": "arn:${Partition}:s3:::${BucketName}"}}


def source() -> dict:
    return {
        "_source": {"pages": ["https://docs.aws.amazon.com/page.html"]},
        "keys": {
            "aws:PrincipalAccount": {"section": "Properties of the principal", "dataType": "String",
                                     "valueType": "Single-valued", "anonymous": {"included": True},
                                     "anonymousValue": {"value": "anonymous"}},
            "aws:PrincipalType": {"section": "Properties of the principal", "anonymous": {"included": True}},
            "aws:PrincipalArn": {"section": "Properties of the principal",
                                 "principalArn": "Use this key to compare the Amazon Resource Name (ARN) of the "
                                                 "principal that made the request with ..."},
            "aws:PrincipalTag/tag-key": {"section": "Properties of the principal",
                                         "principalTag": "Use this key to compare the tag attached to the principal "
                                                         "making the request with ..."},
            "aws:SourceArn": {"section": "Properties of the role session",
                              "sourceArn": "Use this key to compare the Amazon Resource Name (ARN) of the resource "
                                           "making a service-to-service request with ..."},
            "aws:CurrentTime": {"section": "Properties of the request", "always": "This key is always included ...",
                                "requestTime": "Use this key to compare the date and time of the request with ..."},
            "aws:ResourceAccount": {"section": "Properties of the resource",
                                    "resourceAccount": "Use this key to compare the requested resource owner's AWS "
                                                       "account ID with ..."},
            "aws:userid": {"section": "Properties of the principal", "anonymous": {"included": True}},
            "aws:username": {"section": "Properties of the principal", "anonymous": {"included": False}},
            "aws:SourceIp": {"section": "Properties of the network", "redactedOnServiceCalls": "... is redacted.",
                             "requesterAddress": "Use this key to compare the requester's IP address with ...",
                             "throughEndpoint": {"included": False, "sentence": "..., except when ..."}},
            "aws:SourceVpce": {"section": "Properties of the network",
                               "endpointId": "Use this key to compare the VPC endpoint identifier ...",
                               "throughEndpoint": {"included": True, "sentence": "... only if ..."}},
            "aws:SourceVpcArn": {"section": "Properties of the network", "dataType": "ARN", "example": VPC_EXAMPLE,
                                 "endpointVpcArn": "This key returns the ARN of the VPC ...",
                                 "throughEndpoint": {"included": True, "sentence": "... when a request is made ..."},
                                 "supportedServices": {"sentence": "The following services support this key:",
                                                       "services": [
                                                           {"item": "S3 (prefix: s3)", "prefix": "s3",
                                                            "exceptActions": []},
                                                           {"item": "IAM (except for the iam:PassRole action) "
                                                                    "(prefix: iam)", "prefix": "iam",
                                                            "exceptActions": ["iam:PassRole"]}]}},
            "aws:ViaAWSService": {"section": "Properties of the principal",
                                  "forwardedCallValue": {"value": "true", "sentence": "... returns true when ..."},
                                  "directCallValue": {"value": "false", "sentence": "... returns false when ..."}},
            "aws:RequestedRegion": {"section": "Properties of the request",
                                    "regionCalled": "Use this key to compare the AWS Region that was called ..."},
            "aws:SecureTransport": {"section": "Properties of the request",
                                    "sentOverTls": "Use this key to check whether the request was sent using TLS."},
            "aws:CalledVia": {"section": "Properties of the request", "dataType": "String (list)",
                              "valueType": "Multivalued",
                              "chainPosition": {"position": "chain", "sentence": "... an ordered list of each ..."}},
            "aws:CalledViaLast": {"section": "Properties of the request", "dataType": "String",
                                  "chainPosition": {"position": "last", "sentence": "... the last service ..."}},
            "aws:referer": {"section": "Properties of the request", "fromHeader": {"header": "Referer"}},
            "aws:UserAgent": {"section": "Properties of the request", "always": "This key is always included ...",
                              "fromHeader": {"sentence": "... provided by the caller in an HTTP header ..."}},
        },
        "principalValues": {
            "rows": [
                {"principal": "IAM user", "values": {"aws:username": "IAM-user-name", "aws:userid": "unique ID",
                                                     "aws:PrincipalType": "User"}},
                {"principal": "Assumed role", "values": {"aws:username": "(not present)",
                                                         "aws:userid": "role-id:caller-specified-role-name where ...",
                                                         "aws:PrincipalType": "AssumedRole"}},
            ],
            "anonymousCaller": {"values": {
                "aws:username": "(not present)", "aws:userid": "anonymous", "aws:PrincipalType": "Anonymous"}}},
        "headerKeys": [{"key": "aws:UserAgent", "header": "User-Agent", "sentence": "If you match ...",
                        "headerSentence": "This release changes the driver User-Agent header ..."}],
        "forwardedCallService": {"page": "https://docs.aws.amazon.com/fas.html",
                                 "sentence": "When FAS requests are made, ...",
                                 "keys": ["aws:CalledVia", "aws:CalledViaLast"]},
        "keyNameCase": {"page": "https://docs.aws.amazon.com/condition.html",
                        "sentence": "Context key names are not case-sensitive."},
        "forwardedConnection": {"page": "https://docs.aws.amazon.com/fas.html",
                                "notUsed": {"sentence": "When a FAS request is made after ...",
                                            "keys": ["aws:SourceVpce"]},
                                "same": {"sentence": "A FAS request can occur after ...", "keys": ["aws:SourceIP"]}},
        "calledInResourceRegion": {"s3": {"page": "https://docs.aws.amazon.com/s3.html", "sentence": "... 301 ..."}},
        "simulatorContext": {"page": "https://docs.aws.amazon.com/simulator.html", "sentence": "The simulator ...",
                             "contexts": {"Principal": ["aws:PrincipalAccount"],
                                          "Organization": ["aws:PrincipalOrgID", "aws:PrincipalOrgMasterAccountId"]}},
        "gatewayEndpoints": {
            "services": [{"page": "s3.html", "sentence": "... select com.amazonaws.region.s3.",
                          "serviceName": "com.amazonaws.region.s3"},
                         {"page": "ddb.html", "sentence": "... select com.amazonaws.region.dynamodb.",
                          "serviceName": "com.amazonaws.region.dynamodb"}],
            "region": [{"page": "s3.html", "sentence": "A gateway endpoint is available only in the Region ..."}],
            "routeTables": {"page": "gateway.html", "sentence": "All instances in the subnets ..."},
            "addressesInVpc": {"page": "s3.html", "sentence": "... the private addresses in your VPC."}},
        "valueSources": {"request": {"requesterAddress": "...", "sentOverTls": "...", "regionCalled": "...",
                                     "requestTime": "..."},
                         "endpoint": {"endpointId": "...", "endpointVpc": "...", "endpointVpcArn": "..."},
                         "principal": {"principalArn": "...", "principalTag": "..."},
                         "serviceCall": {"sourceArn": "..."}, "session": {}, "resource": {"resourceAccount": "..."}},
        "endpointPolicy": {"page": "access.html", "beside": "An endpoint policy does not override ...",
                           "defaultSentence": "The default endpoint policy grants full access to the endpoint.",
                           "defaultPolicy": {"Statement": [{"Effect": "Allow", "Principal": "*", "Action": "*",
                                                            "Resource": "*"}]}},
    }


def test_each_key_takes_the_facts_its_entry_and_the_principal_table_give():
    keys = r.build(source(), "tools/aws/regen_iam_global_condition_keys.py")["keys"]
    assert keys["aws:PrincipalAccount"] == {"section": "Properties of the principal", "type": "String",
                                            "valueType": "Single-valued", "anonymous": True,
                                            "anonymousValue": "anonymous"}
    assert keys["aws:PrincipalType"]["anonymousValue"] == "Anonymous"
    assert keys["aws:userid"]["anonymousValue"] == "anonymous"
    assert "anonymousValue" not in keys["aws:username"]
    assert keys["aws:SourceIp"]["redactedOnServiceCalls"] is True
    assert keys["aws:referer"]["header"] == "Referer"
    assert keys["aws:UserAgent"] == {"section": "Properties of the request", "always": True, "header": "User-Agent"}


def test_each_key_takes_what_its_entry_says_gives_its_value():
    built = r.build(source(), "generator")
    keys = built["keys"]
    assert keys["aws:SourceIp"]["valueFrom"] == "requesterAddress"
    assert keys["aws:SecureTransport"]["valueFrom"] == "sentOverTls"
    assert keys["aws:RequestedRegion"]["valueFrom"] == "regionCalled"
    assert keys["aws:ViaAWSService"] == {"section": "Properties of the principal", "forwardedCallValue": "true",
                                         "directCallValue": "false"}
    assert built["calledInResourceRegion"] == ["s3"]


def test_each_key_the_forward_access_sessions_page_names_holds_the_service_making_such_a_call():
    keys = r.build(source(), "generator")["keys"]
    assert keys["aws:CalledVia"] == {"section": "Properties of the request", "type": "String (list)",
                                     "valueType": "Multivalued", "forwardedCallService": "chain"}
    assert keys["aws:CalledViaLast"]["forwardedCallService"] == "last"
    assert "forwardedCallService" not in keys["aws:ViaAWSService"]


@pytest.mark.parametrize("change, message", [
    (lambda s: s["forwardedCallService"]["keys"].append("aws:CalledViaFinal"), "has no entry for"),
    (lambda s: s["forwardedCallService"].update(keys=[]), "names no key"),
    (lambda s: s["forwardedCallService"]["keys"].append("aws:ViaAWSService"), "gives it true on one"),
    (lambda s: s["keys"]["aws:CalledViaLast"].pop("chainPosition"), "does not say which of the services in the chain"),
])
def test_a_forward_access_sessions_key_the_page_contradicts_is_refused(change, message):
    changed = source()
    change(changed)
    with pytest.raises(ValueError, match=message):
        r.build(changed, "generator")


def test_each_key_the_forward_access_sessions_page_says_a_call_carries_of_the_initial_request_is_marked():
    keys = r.build(source(), "generator")["keys"]
    # The page's aws:SourceIP is aws:SourceIp: the Condition element page says names match whatever their case.
    assert keys["aws:SourceIp"]["forwardedCallConnection"] == "same"
    assert keys["aws:SourceVpce"]["forwardedCallConnection"] == "notUsed"
    assert "forwardedCallConnection" not in keys["aws:SourceVpcArn"]
    assert "forwardedCallConnection" not in keys["aws:SecureTransport"]


@pytest.mark.parametrize("change, message", [
    (lambda s: s["forwardedConnection"]["same"]["keys"].append("aws:SourceIPv6"), "names aws:SourceIPv6, which"),
    (lambda s: s["forwardedConnection"]["notUsed"]["keys"].append("aws:sourceip"), "both carries the initial "
                                                                                   "request's aws:SourceIp and does"),
    (lambda s: s.pop("keyNameCase"), "no longer says a key's name matches whatever its case"),
])
def test_what_a_forward_access_sessions_call_carries_that_the_pages_contradict_is_refused(change, message):
    changed = source()
    change(changed)
    with pytest.raises(ValueError, match=message):
        r.build(changed, "generator")


def test_a_key_takes_its_value_from_the_principal_the_service_call_the_request_or_the_resource():
    keys = r.build(source(), "generator")["keys"]
    assert keys["aws:PrincipalArn"] == {"section": "Properties of the principal", "valueFrom": "principalArn"}
    assert keys["aws:SourceArn"]["valueFrom"] == "sourceArn"
    assert keys["aws:CurrentTime"] == {"section": "Properties of the request", "always": True,
                                       "valueFrom": "requestTime"}
    assert keys["aws:ResourceAccount"]["valueFrom"] == "resourceAccount"


def test_the_key_of_one_tag_gives_its_name_before_the_tags_key():
    keys = r.build(source(), "generator")["keys"]
    assert keys["aws:PrincipalTag/tag-key"] == {"section": "Properties of the principal", "valueFrom": "principalTag",
                                                "tagKeyPrefix": "aws:PrincipalTag/"}
    assert not any("tagKeyPrefix" in entry for key, entry in keys.items() if key != "aws:PrincipalTag/tag-key")


def test_each_key_says_whether_a_request_made_through_a_vpc_endpoint_carries_it_and_what_the_endpoint_gives():
    keys = r.build(source(), "generator")["keys"]
    assert keys["aws:SourceIp"]["throughEndpoint"] == "never"
    assert keys["aws:SourceVpce"] == {"section": "Properties of the network", "valueFrom": "endpointId",
                                      "throughEndpoint": "only", "forwardedCallConnection": "notUsed"}
    assert keys["aws:SourceVpcArn"]["valueFrom"] == "endpointVpcArn"
    assert keys["aws:SourceVpcArn"]["supportedNamespaces"] == ["iam", "s3"]
    assert keys["aws:SourceVpcArn"]["exceptActions"] == ["iam:PassRole"]
    assert "supportedNamespaces" not in keys["aws:SourceVpce"]


def test_the_gateway_endpoint_services_and_the_default_endpoint_policy_are_given():
    built = r.build(source(), "generator")
    assert built["gatewayEndpointServiceNames"] == {"dynamodb": "com.amazonaws.{region}.dynamodb",
                                                    "s3": "com.amazonaws.{region}.s3"}
    assert built["defaultEndpointPolicy"] == {"Statement": [{"Effect": "Allow", "Principal": "*", "Action": "*",
                                                             "Resource": "*"}]}


def test_each_value_an_endpoint_gives_as_an_arn_is_of_the_type_its_keys_example_matches():
    built = r.build(source(), "generator", formats=FORMATS)
    assert built["endpointArnTypes"] == {"endpointVpcArn": {"namespace": "ec2", "type": "vpc"}}
    assert r.build(source(), "generator")["endpointArnTypes"] == built["endpointArnTypes"]


def test_an_example_two_formats_match_is_refused():
    formats = {**FORMATS, "ec2-copy": {"vpc": FORMATS["ec2"]["vpc"]}}
    with pytest.raises(ValueError, match="matches 2 ARN formats"):
        r.build(source(), "generator", formats=formats)


@pytest.mark.parametrize("change, message", [
    (lambda s: s["keys"]["aws:SourceVpcArn"].pop("example"), "gives no example value"),
    (lambda s: s["keys"]["aws:SourceVpcArn"].update(example="arn:aws:ec2:us-east-1:1:route-table/rtb-1"),
     "matches 0 ARN formats"),
    (lambda s: s["keys"]["aws:SourceVpc"].update(endpointVpcArn="...", dataType="ARN",
                                                 example="arn:aws:ec2:us-east-1:1:subnet/subnet-1"),
     "are ARNs of"),
])
def test_an_endpoint_arn_whose_type_the_examples_do_not_give_is_refused(change, message):
    changed = source()
    changed["keys"]["aws:SourceVpc"] = {"section": "Properties of the network",
                                        "throughEndpoint": {"included": True, "sentence": "... only if ..."}}
    change(changed)
    with pytest.raises(ValueError, match=message):
        r.build(changed, "generator", formats=FORMATS)


@pytest.mark.parametrize("change, message", [
    (lambda s: s["keys"]["aws:SourceIp"].update(sentOverTls="..."), "takes its value from each of"),
    (lambda s: s["keys"]["aws:SourceVpce"].pop("throughEndpoint"), "does not say it is included only"),
    (lambda s: s["keys"]["aws:SourceVpcArn"]["supportedServices"]["services"][0]["exceptActions"].append(
        "iam:PassRole"), "another service's action"),
    (lambda s: s["gatewayEndpoints"]["services"][0].update(serviceName="com.amazonaws.s3"), "no one 'region' label"),
    (lambda s: s["gatewayEndpoints"]["services"][0].update(serviceName="com.amazonaws.region.s4"),
     "no IAM service namespace"),
    (lambda s: s["gatewayEndpoints"]["services"].append({"page": "x.html",
                                                          "serviceName": "cn.com.amazonaws.region.s3"}), "name both"),
    (lambda s: s["keys"]["aws:UserAgent"].pop("fromHeader"), "does not say the caller provides it in"),
    (lambda s: s["keys"]["aws:PrincipalArn"].update(sourceArn="..."), "takes its value from each of"),
    (lambda s: s["keys"]["aws:UserAgent"]["fromHeader"].update(header="X-Agent"), "does not say the caller"),
    (lambda s: s["headerKeys"].append({"key": "aws:UserAgent", "header": "X-Agent"}), "against both"),
    (lambda s: s["headerKeys"].append({"key": "aws:ClientApp", "header": "User-Agent"}), "has no entry for it"),
])
def test_a_source_that_contradicts_itself_is_refused(change, message):
    changed = source()
    change(changed)
    with pytest.raises(ValueError, match=message):
        r.build(changed, "generator")


def test_each_principal_takes_the_type_its_row_gives():
    assert r.build(source(), "generator")["principalTypes"] == {"Assumed role": "AssumedRole", "IAM user": "User"}


@pytest.mark.parametrize("change, message", [
    (lambda rows: rows[0]["values"].pop("aws:PrincipalType"), "gives 'IAM user' no aws:PrincipalType"),
    (lambda rows: rows[0]["values"].update({"aws:PrincipalType": "(not present)"}), "no aws:PrincipalType"),
    (lambda rows: rows.append({"principal": "IAM user", "values": {"aws:PrincipalType": "Account"}}),
     "gives 'IAM user' both 'User' and 'Account'"),
])
def test_a_principal_without_one_type_is_refused(change, message):
    changed = source()
    change(changed["principalValues"]["rows"])
    with pytest.raises(ValueError, match=message):
        r.build(changed, "generator")


def test_two_anonymous_values_that_differ_are_refused():
    changed = source()
    changed["principalValues"]["anonymousCaller"]["values"]["aws:PrincipalAccount"] = "unknown"
    with pytest.raises(ValueError, match="aws:PrincipalAccount has the anonymous value"):
        r.build(changed, "generator")


def test_a_value_for_a_key_anonymous_requests_do_not_include_is_refused():
    changed = source()
    changed["principalValues"]["anonymousCaller"]["values"]["aws:username"] = "anonymous"
    with pytest.raises(ValueError, match="anonymous requests do not include it"):
        r.build(changed, "generator")


def _organized(source_doc: dict) -> dict:
    """The source with `aws:PrincipalOrgID` described as the global condition keys page describes it."""
    source_doc["keys"]["aws:PrincipalOrgID"] = {
        "section": "Properties of the principal",
        "principalOrgId": "Use this key to compare the identifier of the organization in AWS Organizations to which "
                          "the requesting principal belongs with the identifier specified in the policy."}
    source_doc["valueSources"]["principal"]["principalOrgId"] = "Use this key to compare the identifier of the "
    return source_doc


def _model(structures: dict[str, list[str]]) -> dict:
    """A botocore model whose structures are `structures`, each of the members given."""
    return {"shapes": {name: {"type": "structure", "members": {member: {"shape": "String"} for member in members}}
                       for name, members in structures.items()}}


NAMES = {"organizations": "AWS Organizations", "workmail": "Amazon WorkMail", "sts": "AWS Security Token Service"}


def test_a_key_of_a_context_the_page_does_not_describe_is_the_member_named_as_it_is():
    # The policy simulator page: "Organization context: aws:PrincipalOrgID, aws:PrincipalOrgMasterAccountId,
    # aws:PrincipalOrgPaths". aws:PrincipalOrgID's entry names AWS Organizations, botocore's organizations; its
    # Organization structure's member named as aws:PrincipalOrgMasterAccountId is after aws:PrincipalOrg is the key's.
    models = {"organizations": _model({"Organization": ["Id", "Arn", "MasterAccountId"]})}
    built = r.build(_organized(source()), "generator", names=lambda: NAMES, model_of=models.__getitem__)
    assert built["contextMembers"] == {"Organization": {"service": "organizations", "members": {
        "aws:PrincipalOrgMasterAccountId": "MasterAccountId"}}}
    # The principal context's keys name no service, so it is left out; so is a context naming one whose keys are all
    # described.
    assert "Principal" not in built["contextMembers"]
    # The pinned botocore's Organizations describes the management account as MasterAccountId.
    assert r.build(_organized(source()), "generator")["contextMembers"] == built["contextMembers"]


@pytest.mark.parametrize("names, structures, message", [
    ({**NAMES, "organizations-two": "AWS Organizations"}, {"Organization": ["MasterAccountId"]},
     "the keys of the Organization context name organizations, organizations-two, not one service"),
    (NAMES, {"Account": ["MasterAccountId"]}, "organizations has no structure named as the Organization context is"),
    (NAMES, {"Organization": ["Id", "MasterAccountArn"]},
     "aws:PrincipalOrgMasterAccountId, of the Organization context, names no one member of organizations's "
     "Organization"),
])
def test_a_context_member_without_one_source_is_refused(names, structures, message):
    with pytest.raises(ValueError, match=re.escape(message)):
        r.build(_organized(source()), "generator", names=lambda: names, model_of=lambda client: _model(structures))


def test_a_key_of_a_context_the_page_describes_with_nothing_giving_its_value_is_refused():
    # Were the page to describe aws:PrincipalOrgMasterAccountId without saying what it takes its value from, the
    # context would no longer fill it in, and nothing else would.
    organized = _organized(source())
    organized["keys"]["aws:PrincipalOrgMasterAccountId"] = {"section": "Properties of the principal"}
    models = {"organizations": _model({"Organization": ["MasterAccountId"]})}
    with pytest.raises(ValueError, match="aws:PrincipalOrgMasterAccountId, of the Organization context, is described "
                                         "with nothing giving its value"):
        r.build(organized, "generator", names=lambda: NAMES, model_of=models.__getitem__)


def test_check_compares_the_file_with_what_its_source_gives(tmp_path, monkeypatch):
    src = tmp_path / "source.json"
    src.write_text(json.dumps(source()))
    monkeypatch.setattr(r, "SOURCE", src)
    namespaces = tmp_path / "namespaces.json"
    namespaces.write_text(json.dumps({"serviceNamespaces": ["dynamodb", "s3"]}))
    monkeypatch.setattr(r, "NAMESPACES", namespaces)
    resources = tmp_path / "request-resources.json"
    resources.write_text(json.dumps({"arnFormats": FORMATS}))
    monkeypatch.setattr(r, "REQUEST_RESOURCES", resources)
    monkeypatch.setattr(r, "REPO_ROOT", tmp_path)
    output = tmp_path / "iam-global-condition-keys.json"
    assert r.main(["--output", str(output)]) == 0
    assert r.main(["--check", "--output", str(output)]) == 0
    output.write_text(output.read_text().replace('"always": true', '"always": false'))
    assert r.main(["--check", "--output", str(output)]) == 1


def test_the_check_holds_whichever_copy_of_the_pinned_botocore_made_the_file(tmp_path):
    output = tmp_path / "iam-global-condition-keys.json"
    assert r.main(["--output", str(output)]) == 0
    made = json.loads(output.read_text())["_source"]["botocore"]
    output.write_text(output.read_text().replace(json.dumps(made), json.dumps("botocore (another copy)")))
    assert r.main(["--check", "--output", str(output)]) == 0


def test_the_generated_table_is_what_the_vendored_pages_give():
    assert r.main(["--check"]) == 0
