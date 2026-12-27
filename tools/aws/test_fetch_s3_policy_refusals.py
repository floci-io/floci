#!/usr/bin/env python3
"""Tests for fetch_s3_policy_refusals.py, on pages in the layout of the S3 user guide's, checks in the layout of AWS's
evaluation suite's checks of the size of a bucket policy, a record in the layout of AWS's emulator's, and a manifest and
recordings in the layout of the suite's."""

from __future__ import annotations

import json

import pytest

import fetch_s3_policy_refusals as f

TOC = json.dumps({"contents": [
    {"title": "Adding a bucket policy", "href": "add-bucket-policy.html"},
    {"title": "Access points", "href": "access-points.html", "contents": [
        {"title": "Restrictions", "href": "access-points-restrictions.html"}]},
    {"title": "Access Grants", "href": "access-grants.html"},
]})
PAGES = {
    "add-bucket-policy.html": '<div class="awsdocs-note-text"><p>Bucket policies are limited to 20 KB in size.</p>'
                              '</div>',
    "access-points.html": "<p>Use access points to manage access.</p>",
    "access-points-restrictions.html": "<ul><li><p>After you create an access point, you can't change its VPC "
                                       "configuration.</p></li><li><p>Access point policies are limited to 20 KB in "
                                       "size.</p></li></ul>",
    "access-grants.html": "<p>You can use S3 Access Grants to specify varying object-level permissions at scale; "
                          "whereas, bucket policies are limited to 20 KB in size. Granting permissions to objects "
                          "might not be practical, especially since bucket policies are limited to 20 KB in "
                          "size.</p>",
}

# A check of a policy past the size, laid out as the suite's are: the size and the refusal defined at its top, and the
# answer of the call compared with the refusal, beside a refusal of another call naming no size.
CHECK = '''
CHECK = "bucket-policy-over-twenty-kb-rejected"
_MAX_BYTES = 20480
_POLICY_TOO_LARGE = (
    "MalformedPolicy",
    f"Normalized policy document exceeds the maximum allowed size of {_MAX_BYTES} bytes",
)


def _error(fn):
    return "code", "message"


def run(ctx):
    s3 = ctx.client("s3")
    got = _error(lambda: s3.put_bucket_policy(Bucket="b", Policy="{}"))
    assert got == _POLICY_TOO_LARGE, f"expected {_POLICY_TOO_LARGE!r}"
    absent = _error(lambda: s3.get_bucket_policy(Bucket="b"))
    assert absent == ("NoSuchBucketPolicy", "The bucket policy does not exist")
'''
OTHER_CHECK = CHECK.replace("bucket-policy-over-twenty-kb-rejected", "bucket-policy-size-ignores-whitespace") \
    .replace("_MAX_BYTES", "_LIMIT").replace("_POLICY_TOO_LARGE", "_TOO_LARGE")

MODEL = {"operations": {
    "PutBucketPolicy": {"http": {"method": "PUT", "requestUri": "/{Bucket}?policy"},
                        "input": {"shape": "PutBucketPolicyRequest"}},
    "GetBucketPolicy": {"http": {"method": "GET", "requestUri": "/{Bucket}?policy"},
                        "input": {"shape": "GetBucketPolicyRequest"}}},
    "shapes": {"PutBucketPolicyRequest": {"type": "structure", "payload": "Policy",
                                          "members": {"Bucket": {"shape": "BucketName"}, "Policy": {"shape": "Policy"}}},
               "GetBucketPolicyRequest": {"type": "structure", "members": {"Bucket": {"shape": "BucketName"}}},
               "BucketName": {"type": "string"}, "Policy": {"type": "string"}}}

# A record laid out as the emulator's are: what AWS sent, beside what the emulator did, and a replay quoting a detail.
RECORD = """Issue-Corpus-Kind: wire

## Operation
PutBucketPolicy

## Description
Cause 1 of 5: a policy whose Action applies to no resource in its statement is accepted. AWS: 400 Code \
'MalformedPolicy', Message 'Action does not apply to any resource(s) in statement', with <Detail> 'Action "<action>" \
in Statement "<sid>"' where action and sid come from the submitted document. Recorded behavior only.

Replay: body empty where AWS returns MalformedPolicy with Detail 'Action "s3:GetObject" in Statement "Allow"'.
"""


CONTROL_MODEL = {"operations": {
    "PutAccessPointPolicy": {"http": {"method": "PUT", "requestUri": "/v20180820/accesspoint/{name}/policy"},
                             "input": {"shape": "PutAccessPointPolicyRequest"}},
    "PutMultiRegionAccessPointPolicy": {"http": {"method": "POST",
                                                 "requestUri": "/v20180820/async-requests/mrap/put-policy"},
                                        "input": {"shape": "PutMultiRegionAccessPointPolicyRequest"}},
    "CreateAccessPoint": {"http": {"method": "PUT", "requestUri": "/v20180820/accesspoint/{name}"},
                          "input": {"shape": "CreateAccessPointRequest"}}},
    "shapes": {"PutAccessPointPolicyRequest": {"type": "structure", "members": {
                   "Name": {"shape": "AccessPointName"}, "Policy": {"shape": "Policy"}}},
               "PutMultiRegionAccessPointPolicyRequest": {"type": "structure", "members": {
                   "Details": {"shape": "PutMultiRegionAccessPointPolicyInput"}}},
               "PutMultiRegionAccessPointPolicyInput": {"type": "structure", "members": {
                   "Name": {"shape": "AccessPointName"}, "Policy": {"shape": "Policy"}}},
               "CreateAccessPointRequest": {"type": "structure", "members": {
                   "Name": {"shape": "AccessPointName"}, "Bucket": {"shape": "AccessPointName"}}},
               "AccessPointName": {"type": "string"}, "Policy": {"type": "string"}}}

STATEMENT = ('{"Version":"2012-10-17","Statement":[{"Sid":"probe","Effect":"Allow","Principal":{"AWS":"%s"},'
             '"Action":"%s","Resource":"arn:aws:s3:{{region}}:{{account}}:accesspoint/{{ap}}/object/*"}]}')
BUCKET_STATEMENT = ('{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"%s":"%s"},'
                    '"Action":"s3:GetObject","Resource":"arn:aws:s3:::{{bucket}}/*"}]}')
ROOT = "arn:aws:iam::{{account}}:root"
NO_ROLE = "arn:aws:iam::{{account}}:role/{{norole}}"
AP_PATH = "wire/s3control/probe-access-point.json"
BUCKET_PATH = "wire/s3/probe-bucket.json"


def put(policy: str, status: int, error: dict | None = None) -> dict:
    """A step of a recording putting `policy` on the access point and what AWS answered."""
    body = {"ErrorResponse": {"Error": error, "RequestId": "<shaped-not-asserted>"}} if error else None
    return {"service": "s3control", "operation": "PutAccessPointPolicy",
            "input": {"method": "PUT", "path": "/v20180820/accesspoint/{{ap}}/policy",
                      "body": "<PutAccessPointPolicyRequest xmlns=\"http://awss3control.amazonaws.com/doc/"
                              f"2018-08-20/\"><Policy>{policy}</Policy></PutAccessPointPolicyRequest>"},
            "output": {"status": status, "body": body}}


def bucket_put(policy, status: int, error: dict | None = None) -> dict:
    """A step of a recording putting `policy`, text or a JSON value, on the bucket and what AWS answered."""
    return {"service": "s3", "operation": "PutBucketPolicy",
            "input": {"method": "PUT", "path": "/{{bucket}}?policy", "headers": "{}", "body": policy},
            "output": {"status": str(status), "body": {"Error": error} if error else {}}}


def recording(*steps: dict, test: str = "probe-access-point") -> str:
    """A recording laid out as the suite's are: its bindings, the access point created, then `steps`, numbered."""
    created = {"service": "s3control", "operation": "CreateAccessPoint",
               "input": {"method": "PUT", "path": "/v20180820/accesspoint/{{ap}}",
                         "body": "<CreateAccessPointRequest><Bucket>b</Bucket></CreateAccessPointRequest>"},
               "output": {"status": 200}}
    return json.dumps({
        "schema": "sim2real-fixture/v3", "id": test, "metadata": {"service": "s3control"},
        "bindings": [{"name": "account", "kind": "env"}, {"name": "ap", "kind": "input", "pinned": "probe-ap"},
                     {"name": "norole", "kind": "input", "pinned": "probe-norole-{{token}}"},
                     {"name": "token", "kind": "input", "pinned": "t1"},
                     {"name": "bucket", "kind": "generated", "generator": "name", "prefix": "probe-",
                      "suffix_length": 8}],
        "steps": [{"index": index, "phase": "setup" if index == 1 else "task", **step}
                  for index, step in enumerate([created, *steps], start=1)]})


WIRE = recording(
    put("this is not json", 400, {"Code": "MalformedPolicy",
                                  "Message": "Policies must be valid JSON and the first byte must be '{'"}),
    put(STATEMENT % (ROOT, "s3:NotARealAction"), 400, {
        "Code": "MalformedPolicy", "Message": "Policy has invalid action", "Detail": "s3:NotARealAction"}),
    put(STATEMENT % (NO_ROLE, "s3:GetObject"), 400, {
        "Code": "MalformedPolicy", "Message": "Invalid principal in policy", "Detail": f'"AWS" : "{NO_ROLE}"'}),
    put(STATEMENT % (ROOT, "s3:GetObject"), 204))

BUCKET_WIRE = recording(
    bucket_put(BUCKET_STATEMENT % ("AWS", NO_ROLE), 400, {
        "Code": "MalformedPolicy", "Message": "Invalid principal in policy", "Detail": f'"AWS" : "{NO_ROLE}"'}),
    bucket_put(BUCKET_STATEMENT % ("Service", "cloudfront"), 400, {
        "Code": "MalformedPolicy", "Message": "Invalid principal in policy", "Detail": '"SERVICE" : "cloudfront"'}),
    bucket_put(json.loads(BUCKET_STATEMENT % ("AWS", ROOT)), 204),
    bucket_put('{"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"*"},'
               '"Action":"s3:GetObject"}]}', 400, {
                   "Code": "MalformedPolicy", "Message": "Statement is missing required element",
                   "Detail": 'Statement "NO_ID-0" is missing "Resource" element'}),
    test="probe-bucket")

MANIFEST = "\n".join(json.dumps(row) for row in [
    {"kind": "wire", "path": AP_PATH, "operations": ["s3control:CreateAccessPoint", "s3control:PutAccessPointPolicy"]},
    {"kind": "wire", "path": BUCKET_PATH, "operations": ["s3:PutBucketPolicy"]},
    {"kind": "wire", "path": "wire/s3/get-only.json", "operations": ["s3:GetBucketPolicy"]},
    {"kind": "behavioral", "path": "behavioral/s3/check_put.py", "operations": ["s3:PutBucketPolicy"]},
])


def served(pages: dict[str, str] | None = None, check: str = CHECK, other: str = OTHER_CHECK,
           record: str = RECORD, wire: str = WIRE, bucket_wire: str = BUCKET_WIRE, manifest: str = MANIFEST):
    read = {f.TOC_PAGE: TOC, **{f.GUIDE + name: page for name, page in (pages or PAGES).items()},
            f.RAW + f.CHECKS[0]: check, f.RAW + f.CHECKS[1]: other, f.RECORD: record, f.MANIFEST: manifest,
            f.SUITE_RAW + AP_PATH: wire, f.SUITE_RAW + BUCKET_PATH: bucket_wire}
    return read.__getitem__


def built(pages: dict[str, str] | None = None, check: str = CHECK, other: str = OTHER_CHECK,
          record: str = RECORD, wire: str = WIRE, bucket_wire: str = BUCKET_WIRE, manifest: str = MANIFEST) -> dict:
    return f.build(served(pages, check, other, record, wire, bucket_wire, manifest), MODEL, "botocore test",
                   CONTROL_MODEL)


def answers_of(operation: str, answers: list[dict]) -> list[dict]:
    return [answer for answer in answers if answer["operation"] == operation]


def test_each_kind_of_policy_is_limited_to_the_size_its_sentences_give():
    limits = {entry["kind"]: entry for entry in built()["limits"]}
    assert list(limits) == ["access point", "bucket"]
    assert limits["access point"]["kilobytes"] == 20
    assert limits["access point"]["pages"] == [f.GUIDE + "access-points-restrictions.html"]
    assert limits["bucket"]["pages"] == [f.GUIDE + "add-bucket-policy.html", f.GUIDE + "access-grants.html"]
    assert len(limits["bucket"]["sentences"]) == 3


def test_a_sentence_limiting_a_kind_after_other_words_is_of_the_longest_kind_a_sentence_opens_with():
    assert f.kind_of("especially since bucket", {"bucket", "table bucket and table access"}) == "bucket"
    assert f.kind_of("since table bucket and table access", {"bucket", "table bucket and table access"}) == \
        "table bucket and table access"
    assert f.kind_of("Bucket", set()) == "bucket"
    assert f.kind_of("especially since object", {"bucket"}) is None


def test_a_kind_no_sentence_opens_with_stops_the_build():
    pages = {**PAGES, "add-bucket-policy.html": "<p>Note that bucket policies are limited to 20 KB in size.</p>"}
    with pytest.raises(ValueError, match="no sentence opens with"):
        built(pages)


def test_a_sentence_limiting_policies_in_other_words_stops_the_build():
    pages = {**PAGES, "access-points.html": "<p>Access point policies are limited in size to 20 KB.</p>"}
    with pytest.raises(ValueError, match="in words this does not read"):
        built(pages)


def test_a_kind_given_two_sizes_stops_the_build():
    pages = {**PAGES, "access-points.html": "<p>Access point policies are limited to 40 KB in size.</p>"}
    with pytest.raises(ValueError, match="limit access point policies to 40 and 20 KB"):
        built(pages)


def test_a_refusal_naming_a_size_is_the_operation_the_check_calls_with_the_size_written_as_a_placeholder():
    assert built()["refusals"] == [{
        "operation": "PutBucketPolicy",
        "code": "MalformedPolicy",
        "message": "Normalized policy document exceeds the maximum allowed size of {limit} bytes",
        "limit": 20480,
        "checks": ["bucket-policy-over-twenty-kb-rejected", "bucket-policy-size-ignores-whitespace"],
    }]


def test_two_checks_asserting_two_sizes_are_two_refusals():
    other = OTHER_CHECK.replace("_LIMIT = 20480", "_LIMIT = 10240")
    assert [entry["limit"] for entry in built(other=other)["refusals"]] == [10240, 20480]


def test_a_check_asserting_no_refusal_naming_a_size_stops_the_build():
    with pytest.raises(ValueError, match="no refusal of a policy past a size found"):
        built(other=OTHER_CHECK.replace("{_LIMIT}", "20480"))


def test_an_operation_the_model_does_not_have_stops_the_build():
    with pytest.raises(ValueError, match="botocore's S3 model has no operation"):
        built(check=CHECK.replace("s3.put_bucket_policy(", "s3.put_bucket_policyz("))


def test_a_message_holding_a_brace_stops_the_build():
    with pytest.raises(ValueError, match="holds a brace"):
        built(check=CHECK.replace("Normalized policy", "Normalized {{policy}}"))


def test_a_detail_aws_sent_names_each_value_from_the_document_as_a_placeholder():
    assert built()["details"][0] == {
        "service": "s3",
        "operation": "PutBucketPolicy",
        "status": 400,
        "code": "MalformedPolicy",
        "message": "Action does not apply to any resource(s) in statement",
        "detail": 'Action "{action}" in Statement "{sid}"',
    }


def test_a_record_of_no_operation_the_model_has_stops_the_build():
    with pytest.raises(ValueError, match="of no operation"):
        built(record=RECORD.replace("PutBucketPolicy\n", "PutAccessPointPolicy\n"))


def test_the_operations_read_are_those_whose_input_holds_a_policy_at_any_depth():
    assert f.policy_operations(f.suite_models(MODEL, CONTROL_MODEL)) == {
        ("s3", "PutBucketPolicy"), ("s3control", "PutAccessPointPolicy"),
        ("s3control", "PutMultiRegionAccessPointPolicy")}


def test_the_recordings_read_are_those_the_manifest_lists_calling_such_an_operation():
    assert f.recordings(MANIFEST, {("s3", "PutBucketPolicy"), ("s3control", "PutAccessPointPolicy")}) == [
        BUCKET_PATH, AP_PATH]
    assert built()["_source"]["recordings"] == [f.SUITE_RAW + BUCKET_PATH, f.SUITE_RAW + AP_PATH]


def test_a_manifest_listing_no_recording_putting_a_policy_stops_the_build():
    with pytest.raises(ValueError, match="lists no recording putting a policy"):
        built(manifest=MANIFEST.splitlines()[2])


def test_each_policy_put_of_each_recording_is_an_answer_the_values_it_pins_written_in():
    answers = built()["answers"]
    access_point = answers_of("PutAccessPointPolicy", answers)
    assert [answer["status"] for answer in access_point] == [400, 400, 400, 204]
    assert access_point[0] == {"id": "probe-access-point#task#2", "service": "s3control",
                               "operation": "PutAccessPointPolicy",
                               "name": "probe-ap", "policy": "this is not json", "status": 400,
                               "code": "MalformedPolicy",
                               "message": "Policies must be valid JSON and the first byte must be '{'"}
    assert access_point[2]["detail"] == '"AWS" : "arn:aws:iam::{{account}}:role/probe-norole-t1"'
    assert "probe-ap/object/*" in access_point[3]["policy"] and "code" not in access_point[3]


def test_a_bucket_policy_is_the_body_and_a_value_the_recording_leaves_unbound_stays_as_written():
    bucket = answers_of("PutBucketPolicy", built()["answers"])
    assert [answer["id"] for answer in bucket] == [f"probe-bucket#task#{index}" for index in (2, 3, 4, 5)]
    assert bucket[0]["name"] == "{{bucket}}" and bucket[0]["status"] == 400
    assert bucket[0]["service"] == "s3"
    assert bucket[0]["policy"] == BUCKET_STATEMENT % ("AWS", NO_ROLE.replace("{{norole}}", "probe-norole-t1"))


def test_a_policy_the_recording_holds_as_a_json_value_is_written_as_json_text():
    accepted = answers_of("PutBucketPolicy", built()["answers"])[2]
    assert json.loads(accepted["policy"]) == json.loads(BUCKET_STATEMENT % ("AWS", ROOT))
    assert accepted["status"] == 204 and "code" not in accepted


def test_a_detail_an_answer_carries_names_each_value_of_the_refused_statement_it_holds():
    details = built()["details"]
    assert [detail for detail in details if detail["operation"] == "PutAccessPointPolicy"] == [
        {"service": "s3control", "operation": "PutAccessPointPolicy", "status": 400, "code": "MalformedPolicy",
         "message": "Policy has invalid action", "detail": "{action}"},
        {"service": "s3control", "operation": "PutAccessPointPolicy", "status": 400, "code": "MalformedPolicy",
         "message": "Invalid principal in policy", "detail": '"{principal_type}" : "{principal}"',
         "uncased": ["principal_type"]},
    ]


def test_a_value_a_detail_holds_in_capitals_is_a_placeholder_in_capitals_taken_over_one_capitals_leave_alone():
    bucket = [detail for detail in built()["details"] if detail["operation"] == "PutBucketPolicy"]
    assert {"service": "s3", "operation": "PutBucketPolicy", "status": 400, "code": "MalformedPolicy",
            "message": "Invalid principal in policy", "detail": '"{PRINCIPAL_TYPE}" : "{principal}"'} in bucket


def test_a_detail_holding_no_value_of_the_refused_statement_gives_none():
    details = built()["details"]
    assert "Statement is missing required element" not in {detail["message"] for detail in details}
    assert answers_of("PutBucketPolicy", built()["answers"])[3]["detail"] == \
        'Statement "NO_ID-0" is missing "Resource" element'


def test_a_detail_naming_a_value_the_statement_does_not_hold_stops_the_build():
    with pytest.raises(ValueError, match="naming a value the statement does not hold"):
        built(wire=WIRE.replace('"Detail": "s3:NotARealAction"', '"Detail": "s3:NotARealAction in {{bucket}}"'))


def test_a_step_of_such_an_operation_putting_no_policy_stops_the_build():
    with pytest.raises(ValueError, match="puts no policy"):
        built(wire=WIRE.replace("<Policy>this is not json</Policy>", ""))


def test_a_policy_put_at_a_path_not_the_models_uri_stops_the_build():
    with pytest.raises(ValueError, match="not the model's"):
        built(wire=WIRE.replace("/{{ap}}/policy", "/{{ap}}/policies"))


def test_a_value_pinned_by_itself_stops_the_build():
    with pytest.raises(ValueError, match="pins a value by itself"):
        built(wire=WIRE.replace('"pinned": "t1"', '"pinned": "{{token}}x"'))


def test_one_refusal_given_two_details_stops_the_build():
    other = put(STATEMENT % (ROOT, "s3:Other"), 400, {"Code": "MalformedPolicy", "Message": "Policy has invalid action",
                                                       "Detail": "Action s3:Other"})
    with pytest.raises(ValueError, match="two details"):
        built(wire=recording(json.loads(WIRE)["steps"][2], other))


def test_two_details_capitals_cannot_reconcile_stop_the_build():
    as_written = bucket_put(BUCKET_STATEMENT % ("Service", "logging"), 400, {
        "Code": "MalformedPolicy", "Message": "Invalid principal in policy", "Detail": '"Service" : "logging"'})
    with pytest.raises(ValueError, match="two details"):
        built(bucket_wire=recording(*json.loads(BUCKET_WIRE)["steps"][2:3], as_written, test="probe-bucket"))


def test_answers_telling_the_case_of_different_values_stop_the_build():
    role = "arn:aws:iam::111122223333:role/gone"
    in_capitals = put(STATEMENT % (role, "s3:GetObject"), 400, {
        "Code": "MalformedPolicy", "Message": "Invalid principal in policy", "Detail": f'"AWS" : "{role.upper()}"'})
    unique_id = put(STATEMENT % ("AIDAEXAMPLE", "s3:GetObject"), 400, {
        "Code": "MalformedPolicy", "Message": "Invalid principal in policy", "Detail": '"AWS" : "AIDAEXAMPLE"'})
    with pytest.raises(ValueError, match="telling the case of different values"):
        built(wire=recording(in_capitals, unique_id))


def test_a_detail_naming_values_it_does_not_hold_stops_the_build():
    with pytest.raises(ValueError, match="its detail holds"):
        built(record=RECORD.replace("where action and sid", "where action and principal"))


def test_a_detail_given_in_other_words_stops_the_build():
    with pytest.raises(ValueError, match="in words this does not read"):
        built(record=RECORD.replace("come from the submitted document", "are taken from the document"))


def test_a_record_giving_no_detail_stops_the_build():
    with pytest.raises(ValueError, match="gives no detail AWS sent"):
        built(record="## Operation\nPutBucketPolicy\n\n## Description\nNothing.\n")


def test_the_vendored_file_holds_the_refusal_and_the_limits_the_java_reads():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    refusals = {entry["operation"]: entry for entry in vendored["refusals"]}
    assert refusals["PutBucketPolicy"]["limit"] == 20480
    assert {entry["kind"] for entry in vendored["limits"]} >= {"bucket", "access point"}
    assert {(entry["operation"], entry["message"]) for entry in vendored["details"]} >= {
        ("PutBucketPolicy", "Action does not apply to any resource(s) in statement"),
        ("PutBucketPolicy", "Policy has invalid action"),
        ("PutBucketPolicy", "Policy has invalid resource"),
        ("PutBucketPolicy", "Invalid principal in policy"),
        ("PutAccessPointPolicy", "Policy has invalid action"),
        ("PutAccessPointPolicy", "Policy has invalid resource"),
        ("PutAccessPointPolicy", "Invalid principal in policy")}
    assert {answer["operation"] for answer in vendored["answers"]} >= {"PutBucketPolicy", "PutAccessPointPolicy"}
