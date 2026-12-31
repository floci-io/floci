"""Tests for regen_rest_routes.

Run with: pytest tools/aws -q  (or: make aws-data-test)
"""
from __future__ import annotations

import gzip
import json
from pathlib import Path

import pytest

import regen_rest_routes as r
from served_namespaces import reference_namespaces


def model(protocol: str, api_version: str, **operations: tuple[str, str]) -> dict:
    return {
        "metadata": {"protocol": protocol, "apiVersion": api_version, "endpointPrefix": "svc"},
        "operations": {name: {"http": {"method": method, "requestUri": uri}} for name, (method, uri) in operations.items()},
    }


def signed(model_doc: dict, endpoint_prefix: str, signing_name: str | None = None) -> dict:
    """The model with the endpoint prefix its metadata gives, and the signing name where it gives one."""
    model_doc["metadata"]["endpointPrefix"] = endpoint_prefix
    if signing_name is not None:
        model_doc["metadata"]["signingName"] = signing_name
    return model_doc


def shaped(model_doc: dict, operation: str, required: dict[str, tuple[str, str]], deprecated: bool = False) -> dict:
    """The model with the operation's input requiring each member, at its location under its name on the wire."""
    shape = f"{operation}Request"
    model_doc.setdefault("shapes", {})[shape] = {
        "type": "structure", "required": sorted(required),
        "members": {member: {"shape": "String", "location": location, "locationName": wire}
                    for member, (location, wire) in required.items()},
    }
    model_doc["shapes"]["String"] = {"type": "string"}
    model_doc["operations"][operation]["input"] = {"shape": shape}
    if deprecated:
        model_doc["operations"][operation]["deprecated"] = True
    return model_doc


def test_each_operation_keeps_its_method_and_request_uri_under_its_scope():
    doc = r.build({
        "s3": signed(model("rest-xml", "2006-03-01", GetObject=("GET", "/{Bucket}/{Key+}?x-id=GetObject"),
                           DeleteBucketCors=("DELETE", "/{Bucket}?cors")), "s3"),
        "apigatewayv2": signed(model("rest-json", "2018-11-29", GetApis=("GET", "/v2/apis")), "apigateway"),
        "s3control": signed(model("rest-json", "2018-08-20", GetPublicAccessBlock=(
            "GET", "/v20180820/configuration/publicAccessBlock")), "s3-control", "s3"),
    }, "botocore test")

    assert doc["_source"] == {"generator": "tools/aws/regen_rest_routes.py", "botocore": "botocore test"}
    assert list(doc["models"]) == ["apigatewayv2", "s3", "s3control"]
    assert doc["models"]["s3"] == {
        "credentialScope": "s3",
        "apiVersion": "2006-03-01",
        "operations": {
            "DeleteBucketCors": {"method": "DELETE", "requestUri": "/{Bucket}?cors"},
            "GetObject": {"method": "GET", "requestUri": "/{Bucket}/{Key+}?x-id=GetObject"},
        },
    }
    # A model is authorized under the scope its own metadata signs with, which need not be its own name: its endpoint
    # prefix, or the signing name it gives instead, as S3 Control signs for s3 at the s3-control prefix.
    assert doc["models"]["apigatewayv2"]["credentialScope"] == "apigateway"
    assert doc["models"]["s3control"]["credentialScope"] == "s3"


def test_scopes_read_each_models_latest_api_version_signing_name_or_endpoint_prefix(tmp_path, monkeypatch):
    versions = {
        # The latest API version is the one read: the older one's metadata would give another scope.
        "apigatewayv2": {"2017-01-01": signed(model("rest-json", "2017-01-01"), "apigateway-old"),
                         "2018-11-29": signed(model("rest-json", "2018-11-29"), "apigateway", "apigateway")},
        # A signing name is read over the endpoint prefix, as S3 Control signs for s3 at s3-control.
        "s3control": {"2018-08-20": signed(model("rest-json", "2018-08-20"), "s3-control", "s3")},
        # With no signing name, the endpoint prefix is the scope.
        "efs": {"2015-02-01": signed(model("rest-json", "2015-02-01"), "elasticfilesystem")},
    }
    for name, by_version in versions.items():
        for version, found in by_version.items():
            directory = tmp_path / name / version
            directory.mkdir(parents=True)
            with gzip.open(directory / "service-2.json.gz", "wt", encoding="utf-8") as f:
                json.dump(found, f)
    r.scopes.cache_clear()
    try:
        assert r.scopes(tmp_path) == {"apigatewayv2": "apigateway", "s3control": "s3", "efs": "elasticfilesystem"}
    finally:
        r.scopes.cache_clear()


def test_each_operation_is_rendered_on_a_line_of_its_own():
    doc = r.build({"s3": model("rest-xml", "2006-03-01", GetObject=("GET", "/{Bucket}/{Key+}"),
                               HeadBucket=("HEAD", "/{Bucket}"))}, "botocore test")
    text = r.render(doc)

    assert json.loads(text) == doc
    assert '        "GetObject": {"method": "GET", "requestUri": "/{Bucket}/{Key+}"},' in text.splitlines()


def test_an_older_api_version_keeps_its_own_routes_beside_the_latest():
    doc = r.build({
        "lambda": model("rest-json", "2015-03-31", GetFunction=("GET", "/2015-03-31/functions/{FunctionName}")),
        "lambda@2014-11-11": model("rest-json", "2014-11-11",
                                   AddEventSource=("POST", "/2014-11-13/event-source-mappings/"),
                                   GetFunction=("GET", "/2014-11-13/functions/{FunctionName}")),
    }, "botocore test")

    assert list(doc["models"]) == ["lambda"]
    assert doc["models"]["lambda"] == {
        "credentialScope": "svc",
        "apiVersion": "2015-03-31",
        "operations": {"GetFunction": {"method": "GET", "requestUri": "/2015-03-31/functions/{FunctionName}"}},
        "olderVersions": {"2014-11-11": {"operations": {
            "AddEventSource": {"method": "POST", "requestUri": "/2014-11-13/event-source-mappings/"},
            "GetFunction": {"method": "GET", "requestUri": "/2014-11-13/functions/{FunctionName}"},
        }}},
    }
    text = r.render(doc)
    assert json.loads(text) == doc
    assert ('            "AddEventSource": {"method": "POST", "requestUri": "/2014-11-13/event-source-mappings/"},'
            in text.splitlines())


def test_an_older_route_a_newer_version_gives_the_same_operation_alike_is_left_to_the_newer():
    # A request on a route two versions give one operation alike is told apart by nothing, so it is the newer one's.
    doc = r.build({
        "svc": model("rest-json", "2019-01-25", ListThings=("GET", "/things"), GetThing=("GET", "/things/{Name}")),
        "svc@2018-10-01": model("rest-json", "2018-10-01", ListThings=("GET", "/things"),
                                GetThing=("GET", "/v1/things/{Id}")),
        "svc@2017-01-01": model("rest-json", "2017-01-01", GetThing=("GET", "/v1/things/{ThingId}")),
    }, "botocore test")
    assert doc["models"]["svc"]["olderVersions"] == {
        "2018-10-01": {"operations": {"GetThing": {"method": "GET", "requestUri": "/v1/things/{Id}"}}}}


def test_an_older_route_requiring_other_members_than_the_newer_ones_is_kept():
    # A request carrying the query parameter only the older version requires is told apart by it.
    latest = model("rest-json", "2019-01-25", ListThings=("GET", "/things"))
    older = shaped(model("rest-json", "2018-10-01", ListThings=("GET", "/things")), "ListThings",
                   {"Kind": ("querystring", "kind")})
    doc = r.build({"svc": latest, "svc@2018-10-01": older}, "botocore test")
    assert doc["models"]["svc"]["olderVersions"]["2018-10-01"]["operations"] == {
        "ListThings": {"method": "GET", "requestUri": "/things"}}


def test_an_operation_the_latest_signs_for_another_service_is_left_out_of_its_older_versions():
    # botocore ships endpoint rules for the latest version alone, so its signing holds for every version.
    latest = model("rest-json", "2019-01-25", ListThings=("GET", "/things"), WriteThing=("POST", "/write"))
    older = model("rest-json", "2018-10-01", ListThings=("GET", "/v1/things"), WriteThing=("POST", "/v1/write"))
    doc = r.build({"svc": latest, "svc@2018-10-01": older}, "botocore test",
                  elsewhere={"svc": {"WriteThing": "other"}})
    assert list(doc["models"]["svc"]["operations"]) == ["ListThings"]
    assert list(doc["models"]["svc"]["olderVersions"]["2018-10-01"]["operations"]) == ["ListThings"]


def test_an_older_api_version_signed_for_another_scope_or_taking_anothers_route_is_refused():
    with pytest.raises(SystemExit):
        r.build({"lambda": model("rest-json", "2015-03-31", GetFunction=("GET", "/functions/{FunctionName}")),
                 "lambda@2014-11-11": signed(model("rest-json", "2014-11-11", GetFunction=(
                     "GET", "/functions/{FunctionName}")), "lambda-old")}, "botocore test")
    # A request an SDK of either API version sends on the route is one two operations' routes take alike.
    with pytest.raises(SystemExit):
        r.build({"lambda": model("rest-json", "2015-03-31", GetFunction=("GET", "/functions/{FunctionName}")),
                 "lambda@2014-11-11": model("rest-json", "2014-11-11", GetEventSource=(
                     "GET", "/functions/{UUID}"))}, "botocore test")


def test_every_api_version_of_a_model_is_loaded(tmp_path, monkeypatch):
    for version in ("2014-11-11", "2015-03-31"):
        directory = tmp_path / "lambda" / version
        directory.mkdir(parents=True)
        with gzip.open(directory / "service-2.json.gz", "wt", encoding="utf-8") as f:
            json.dump(model("rest-json", version, Ping=("GET", f"/{version}/ping")), f)

    assert {key: found["metadata"]["apiVersion"] for key, found in r.load_models(tmp_path).items()} == {
        "lambda": "2015-03-31", "lambda@2014-11-11": "2014-11-11"}


def test_a_model_that_is_not_rest_is_refused():
    with pytest.raises(SystemExit):
        r.build({"s3": model("json", "2006-03-01", GetObject=("POST", "/"))}, "botocore test")


def test_check_passes_on_a_fresh_generation_and_fails_on_a_stale_one(tmp_path, monkeypatch):
    monkeypatch.setattr(r, "DOCUMENTED", {})
    monkeypatch.setattr(r, "ROUTED", {})
    monkeypatch.setattr(r, "LEGACY", {})
    for name in ("lambda", "s3"):
        directory = tmp_path / "data" / name / "2020-01-01"
        directory.mkdir(parents=True)
        with gzip.open(directory / "service-2.json.gz", "wt", encoding="utf-8") as f:
            json.dump(model("rest-json", "2020-01-01", Ping=("GET", "/ping")), f)
    output = tmp_path / "rest-routes.json"
    data = ["--botocore-data", str(tmp_path / "data"), "--output", str(output)]

    assert r.main(data) == 0
    assert r.main(data + ["--check"]) == 0
    output.write_text(output.read_text(encoding="utf-8").replace("/ping", "/pong"), encoding="utf-8")
    assert r.main(data + ["--check"]) == 1


def test_a_route_naming_two_operations_a_request_cannot_tell_apart_is_refused():
    with pytest.raises(SystemExit):
        r.build({"lambda": model("rest-json", "2015-03-31", GetByName=("GET", "/things/{Name}"),
                                 GetById=("GET", "/things/{Id}/"))}, "botocore test")
    with pytest.raises(SystemExit):
        r.build({"s3": model("rest-xml", "2006-03-01", PutObject=("PUT", "/{Bucket}/{Key+}"),
                             UploadPart=("PUT", "/{Bucket}/{Key+}"))}, "botocore test")
    # One operation in two models of a scope, two routes a query tells apart, and two operations on one route that
    # what botocore requires tells apart, all pass.
    doc = r.build({
        "lambda": model("rest-json", "2015-03-31", ListTags=("GET", "/tags/{ARN}"), GetThing=("GET", "/things/{Name}"),
                        ListThingTags=("GET", "/things/{Name}?tagging")),
        "lambda-microvms": model("rest-json", "2025-01-01", ListTags=("GET", "/tags/{Resource}")),
        "s3": shaped(model("rest-xml", "2006-03-01", PutObject=("PUT", "/{Bucket}/{Key+}"),
                           UploadPart=("PUT", "/{Bucket}/{Key+}")), "UploadPart",
                     {"PartNumber": ("querystring", "partNumber"), "UploadId": ("querystring", "uploadId")}),
    }, "botocore test")
    assert "handRouted" not in doc
    # Only a route several operations share carries conditions; one operation in two models is one operation.
    assert "requires" not in doc["models"]["lambda"]["operations"]["ListTags"]
    assert "requires" not in doc["models"]["lambda"]["operations"]["GetThing"]


def test_operations_sharing_a_route_carry_the_query_parameters_and_headers_botocore_requires():
    s3 = model("rest-xml", "2006-03-01", PutObject=("PUT", "/{Bucket}/{Key+}"), CopyObject=("PUT", "/{Bucket}/{Key+}"),
               UploadPart=("PUT", "/{Bucket}/{Key+}"), UploadPartCopy=("PUT", "/{Bucket}/{Key+}"))
    shaped(s3, "CopyObject", {"CopySource": ("header", "x-amz-copy-source")})
    shaped(s3, "UploadPart", {"PartNumber": ("querystring", "partNumber"), "UploadId": ("querystring", "uploadId")})
    shaped(s3, "UploadPartCopy", {"CopySource": ("header", "x-amz-copy-source"),
                                  "PartNumber": ("querystring", "partNumber"), "UploadId": ("querystring", "uploadId")})
    operations = r.build({"s3": s3}, "botocore test")["models"]["s3"]["operations"]
    assert "requires" not in operations["PutObject"]
    assert operations["CopyObject"]["requires"] == {"headers": ["x-amz-copy-source"]}
    assert operations["UploadPart"]["requires"] == {"query": ["partNumber", "uploadId"]}
    assert operations["UploadPartCopy"]["requires"] == {"query": ["partNumber", "uploadId"],
                                                        "headers": ["x-amz-copy-source"]}


def test_what_any_two_operations_of_a_route_require_together_must_be_what_one_of_them_requires():
    # A request carrying both `a` and `b` would satisfy both operations, and none requires all it carries.
    route = model("rest-xml", "2006-03-01", WithA=("PUT", "/{Bucket}/{Key+}"), WithB=("PUT", "/{Bucket}/{Key+}"))
    shaped(route, "WithA", {"A": ("querystring", "a")})
    shaped(route, "WithB", {"B": ("header", "x-b")})
    with pytest.raises(SystemExit):
        r.build({"s3": route}, "botocore test")
    # An operation requiring both settles it, as UploadPartCopy settles CopyObject's header and UploadPart's query.
    route["operations"]["WithBoth"] = {"http": {"method": "PUT", "requestUri": "/{Bucket}/{Key+}"}}
    shaped(route, "WithBoth", {"A": ("querystring", "a"), "B": ("header", "x-b")})
    assert set(r.build({"s3": route}, "botocore test")["models"]["s3"]["operations"]) == {"WithA", "WithB", "WithBoth"}


def test_a_deprecated_operation_yields_to_the_current_one_of_its_route_and_conditions():
    s3 = model("rest-xml", "2006-03-01", GetBucketLifecycle=("GET", "/{Bucket}?lifecycle"),
               GetBucketLifecycleConfiguration=("GET", "/{Bucket}?lifecycle"))
    operations = r.build({"s3": shaped(s3, "GetBucketLifecycle", {}, deprecated=True)},
                         "botocore test")["models"]["s3"]["operations"]
    assert operations["GetBucketLifecycle"]["deprecated"] is True
    assert "deprecated" not in operations["GetBucketLifecycleConfiguration"]
    # Two deprecated ones, or two current ones, a request still cannot tell apart.
    both = model("rest-xml", "2006-03-01", GetBucketLifecycle=("GET", "/{Bucket}?lifecycle"),
                 GetBucketLifecycleConfiguration=("GET", "/{Bucket}?lifecycle"))
    shaped(both, "GetBucketLifecycle", {}, deprecated=True)
    shaped(both, "GetBucketLifecycleConfiguration", {}, deprecated=True)
    with pytest.raises(SystemExit):
        r.build({"s3": both}, "botocore test")


def test_an_operation_signed_for_another_service_on_every_request_is_left_out_of_the_scope():
    from botocore.loaders import Loader
    partitions = Loader().load_data("partitions")
    ruleset = {
        "version": "1.0",
        "parameters": {"Region": {"type": "String", "builtIn": "AWS::Region"},
                       "UseOtherControl": {"type": "Boolean"}, "Bucket": {"type": "String"}},
        "rules": [
            {"type": "endpoint", "conditions": [{"fn": "booleanEquals", "argv": [{"ref": "UseOtherControl"}, True]}],
             "endpoint": {"url": "https://other-control.example",
                          "properties": {"authSchemes": [{"name": "sigv4", "signingName": "other"}]}}},
            {"type": "endpoint", "conditions": [],
             "endpoint": {"url": "https://s3.example",
                          "properties": {"authSchemes": [{"name": "sigv4", "signingName": "s3"}]}}},
        ],
    }
    s3 = model("rest-xml", "2006-03-01", ListBuckets=("GET", "/"), ListOtherBuckets=("GET", "/"),
               CreateBucket=("PUT", "/{Bucket}"))
    s3["metadata"]["signingName"] = "s3"
    s3["operations"]["ListOtherBuckets"]["staticContextParams"] = {"UseOtherControl": {"value": True}}
    # A member of its own bound to an endpoint parameter decides the endpoint per request: not every request's.
    s3["operations"]["CreateBucket"]["staticContextParams"] = {"UseOtherControl": {"value": True}}
    shaped(s3, "CreateBucket", {"Bucket": ("uri", "Bucket")})
    s3["shapes"]["CreateBucketRequest"]["members"]["Bucket"]["contextParam"] = {"name": "Bucket"}

    elsewhere = r.signed_elsewhere({"s3": s3}, {"s3": ruleset}, partitions)
    assert elsewhere == {"s3": {"ListOtherBuckets": "other"}}
    doc = r.build({"s3": s3}, "botocore test", elsewhere=elsewhere)
    assert set(doc["models"]["s3"]["operations"]) == {"ListBuckets", "CreateBucket"}
    assert doc["models"]["s3"]["signedElsewhere"] == {"ListOtherBuckets": "other"}
    assert '"signedElsewhere": {"ListOtherBuckets": "other"}' in r.render(doc)
    # Without it, GET / names two operations a request cannot tell apart.
    with pytest.raises(SystemExit):
        r.build({"s3": s3}, "botocore test")


@pytest.mark.parametrize("status", [400, 401, 402, 403])
def test_denial_status_comes_from_the_declared_error_shape(status):
    service = model("rest-json", "2020-01-01", GetThing=("GET", "/things/{Name}"))
    service["operations"]["GetThing"]["errors"] = [{"shape": "Denied"}]
    service["shapes"] = {
        "Denied": {"type": "structure", "exception": True,
                   "error": {"code": "AccessDeniedException", "httpStatusCode": status}},
        "Unused": {"type": "structure", "exception": True,
                   "error": {"code": "AccessDeniedException", "httpStatusCode": 499}},
    }
    doc = r.build({"quicksight": service}, "botocore test")
    assert doc["models"]["quicksight"]["accessDeniedStatus"] == status
    assert json.loads(r.render(doc))["models"]["quicksight"]["accessDeniedStatus"] == status


def test_a_declared_denial_botocore_gives_no_status_takes_smithys_client_error_default():
    service = model("rest-json", "2020-01-01", GetThing=("GET", "/things/{Name}"))
    service["operations"]["GetThing"]["errors"] = [{"shape": "AccessDeniedException"}]
    service["shapes"] = {"AccessDeniedException": {"type": "structure", "exception": True}}
    doc = r.build({"signin": service}, "botocore test")
    assert doc["models"]["signin"]["accessDeniedStatus"] == 400


@pytest.mark.parametrize("code, shape, expected", [
    ("AccessDenied", {"exception": True, "error": {"code": "AccessDenied", "httpStatusCode": 403}}, 403),
    ("AuthorizationError", {"exception": True, "error": {"code": "AuthorizationError", "httpStatusCode": 403}}, 403),
    ("AccessDeniedException", {"exception": True, "fault": True, "error": {}}, 500),
])
def test_the_access_denied_error_is_read_with_its_code_and_status(code, shape, expected):
    service = model("rest-json", "2020-01-01", GetThing=("GET", "/things/{Name}"))
    service["operations"]["GetThing"]["errors"] = [{"shape": code}]
    service["shapes"] = {code: shape}
    assert r.access_denied_error(service) == {"code": code, "status": expected}


def test_a_model_declaring_two_access_denied_errors_is_refused():
    service = model("rest-json", "2020-01-01", GetThing=("GET", "/things/{Name}"))
    service["operations"]["GetThing"]["errors"] = [{"shape": "First"}, {"shape": "Second"}]
    service["shapes"] = {"First": {"exception": True, "error": {"code": "AccessDenied"}},
                         "Second": {"exception": True, "error": {"code": "AccessDeniedException"}}}
    with pytest.raises(SystemExit, match="several access denied errors"):
        r.access_denied_error(service)


def test_a_non_denial_error_does_not_supply_the_denial_status():
    service = model("rest-json", "2020-01-01", GetThing=("GET", "/things/{Name}"))
    service["operations"]["GetThing"]["errors"] = [{"shape": "ValidationException"}]
    service["shapes"] = {"ValidationException": {"error": {"httpStatusCode": 400}}}
    doc = r.build({"quicksight": service}, "botocore test")
    assert "accessDeniedStatus" not in doc["models"]["quicksight"]


def test_models_sharing_a_scope_each_keep_their_own_denial_status():
    """Kinesis Video Streams answers 401, and its WebRTC storage, signed for the same name, 403."""
    first = model("rest-json", "2020-01-01", GetThing=("GET", "/things/{Name}"))
    second = model("rest-json", "2020-01-01", GetOther=("GET", "/others/{Name}"))
    for service, operation, status in ((first, "GetThing", 401), (second, "GetOther", 403)):
        service["metadata"]["endpointPrefix"] = "kinesisvideo"
        service["operations"][operation]["errors"] = [{"shape": "AccessDeniedException"}]
        service["shapes"] = {"AccessDeniedException": {"error": {"httpStatusCode": status}}}
    models = r.build({"kinesisvideo": first, "kinesis-video-webrtc-storage": second}, "botocore test")["models"]
    assert {name: entry["accessDeniedStatus"] for name, entry in models.items()} == {
        "kinesisvideo": 401, "kinesis-video-webrtc-storage": 403}


def test_an_operation_no_request_can_be_told_apart_as_is_left_out_with_its_reason(monkeypatch):
    first = model("rest-json", "2020-01-01", PrepareAgent=("POST", "/agents/{agentId}/"))
    second = model("rest-json", "2020-01-01", InvokeInlineAgent=("POST", "/agents/{sessionId}"),
                   Retrieve=("POST", "/retrieve"))
    for service in (first, second):
        service["metadata"]["endpointPrefix"] = "bedrock"
    models = {"bedrock-agent": first, "bedrock-agent-runtime": second}
    built = r.build(models, "botocore test")
    entry = json.loads(r.render(built))["models"]["bedrock-agent-runtime"]
    assert set(entry["operations"]) == {"Retrieve"} and set(entry["notRouted"]) == {"InvokeInlineAgent"}
    monkeypatch.setattr(r, "NOT_ROUTED", {})
    with pytest.raises(SystemExit, match="cannot tell apart"):
        r.build(models, "botocore test")
    # A reason outliving its operation fails.
    monkeypatch.setattr(r, "NOT_ROUTED", {"bedrock-agent": {"Gone": "no longer there"}})
    with pytest.raises(SystemExit, match="Gone"):
        r.build(models, "botocore test")


def test_a_deprecated_operation_gives_way_to_one_of_its_own_model_alone():
    old = model("rest-json", "2020-01-01", StartImport=("POST", "/imports/"))
    new = model("rest-json", "2020-01-01", ListImports=("POST", "/imports/"))
    old["operations"]["StartImport"]["deprecated"] = True
    for service in (old, new):
        service["metadata"]["endpointPrefix"] = "lex"
    with pytest.raises(SystemExit, match="cannot tell apart"):
        r.build({"lex-one": old, "lex-two": new}, "botocore test")
    both = model("rest-json", "2020-01-01", StartImport=("POST", "/imports/"), ListImports=("POST", "/imports/"))
    both["operations"]["StartImport"]["deprecated"] = True
    assert set(r.build({"lex-one": both}, "botocore test")["models"]["lex-one"]["operations"]) == {
        "StartImport", "ListImports"}


def test_every_model_whose_latest_api_version_speaks_rest_is_read(tmp_path):
    for name, version, protocol in (("svc", "2020-01-01", "json"), ("svc", "2021-01-01", "rest-json"),
                                    ("xml", "2020-01-01", "rest-xml"), ("query", "2020-01-01", "query"),
                                    ("moved", "2020-01-01", "rest-json"), ("moved", "2021-01-01", "json")):
        directory = tmp_path / name / version
        directory.mkdir(parents=True)
        (directory / "service-2.json").write_text(json.dumps(model(protocol, version, Ping=("GET", "/ping"))))
    (tmp_path / "empty").mkdir()
    assert r.model_names(tmp_path) == ("svc", "xml")


def test_a_model_not_read_signs_for_a_name_the_reference_has_no_namespace_for():
    data, _ = r.resolve_botocore_data(None)
    scopes = json.loads((r.REPO_ROOT / "src/main/resources/aws/iam-authorized-actions.json").read_text(
        encoding="utf-8"))["scopeNamespaces"]
    for name in r.NOT_READ:
        assert name not in r.model_names(data)
        scope = r.credential_scope(r.load_model(r.latest_model_dir(data, name)))
        assert scopes.get(scope, scope) not in reference_namespaces()


def test_the_vendored_models_are_those_botocore_gives_and_not_the_documented_endpoints(tmp_path):
    vendored = tmp_path / "rest-routes.json"
    vendored.write_text(json.dumps({"models": {"svc": {}, "page": {"documented": {}}}}))
    assert r.routed_models(vendored) == {"svc"}


@pytest.mark.parametrize("name", ["controltower", "fis", "resource-explorer-2", "signer"])
@pytest.mark.parametrize("operation,method,source", [
    ("TagResource", "POST", "body"),
    ("UntagResource", "DELETE", "?resourceArn"),
    ("ListTagsForResource", "GET", "?resourceArn"),
])
def test_shared_tag_alternative_keeps_actual_member_source(name, operation, method, source):
    doc = r.build({name: model("rest-json", "2020-01-01", **{operation: (method, "/tags/{resourceArn}")})}, "test")
    route = doc["models"][name]["operations"][operation]
    assert route["requestUri"] == "/tags/{resourceArn+}"
    assert route["alternatives"] == [{"requestUri": "/tags", "located": {"resourceArn": source}}]
    assert json.loads(r.render(doc)) == doc


def test_shared_tag_alternative_collision_is_rejected():
    with pytest.raises(SystemExit, match="one route names more than one operation"):
        r.build({"controltower": model("rest-json", "2020-01-01",
            TagResource=("POST", "/tags/{resourceArn}"), OtherOperation=("POST", "/tags"))}, "test")


@pytest.mark.parametrize("name", ["payment-cryptography-data", "signer", "xray", "guardduty",
                                  "resource-explorer-2", "athena"])
def test_a_model_a_route_filter_moves_under_a_prefix_keeps_its_own_paths(name):
    # IAM matches a moved request on its path without the prefix its filter records, so the routes are the model's.
    doc = r.build({name: model("rest-json", "2020-01-01", GetThing=("GET", "/things/{ThingId}"))}, "test")
    assert doc["models"][name]["operations"]["GetThing"]["requestUri"] == "/things/{ThingId}"


def test_a_service_tagging_with_put_keeps_the_bare_post_the_shared_controller_serves():
    # API Gateway v1 tags with PUT on /tags/{resource_arn}, and SharedTagsController's bare /tags tags with a POST
    # naming the ARN in its body whatever the service's method, so that alternative says it is a POST.
    doc = r.build({"apigateway": model("rest-json", "2015-07-09", TagResource=("PUT", "/tags/{resource_arn}"),
                                       UntagResource=("DELETE", "/tags/{resource_arn}"),
                                       GetTags=("GET", "/tags/{resource_arn}"))}, "test")
    operations = doc["models"]["apigateway"]["operations"]
    assert operations["TagResource"] == {"method": "PUT", "requestUri": "/tags/{resource_arn+}", "alternatives": [
        {"method": "POST", "requestUri": "/tags", "located": {"resourceArn": "body"}}]}
    assert operations["UntagResource"]["alternatives"] == [
        {"requestUri": "/tags", "located": {"resourceArn": "?resourceArn"}}]
    assert operations["GetTags"]["alternatives"] == [{"requestUri": "/tags", "located": {"resourceArn": "?resourceArn"}}]
    assert json.loads(r.render(doc)) == doc


def test_an_alternative_is_keyed_by_its_own_method():
    # The bare POST of a PUT tags route collides with another operation's POST /tags, never with a PUT /tags.
    with pytest.raises(SystemExit, match="one route names more than one operation"):
        r.build({"apigateway": model("rest-json", "2015-07-09", TagResource=("PUT", "/tags/{resource_arn}"),
                                     CreateTag=("POST", "/tags"))}, "test")
    r.build({"apigateway": model("rest-json", "2015-07-09", TagResource=("PUT", "/tags/{resource_arn}"),
                                 PutTags=("PUT", "/tags"))}, "test")


def test_a_legacy_route_is_an_alternative_keyed_by_its_own_method():
    # The sesv2 model moved its list operations to the POST /v2/email/list-* routes between botocore 1.43.105 and
    # 1.43.104; an SDK built on the model before the move sends the legacy GETs still, checked as the same actions
    # (floci-io/floci#9818).
    held = {"release": "1.43.104", "routes": {
        "ListEmailIdentities": [{"method": "GET", "requestUri": "/v2/email/identities"}],
        "ListConfigurationSets": [{"method": "GET", "requestUri": "/v2/email/configuration-sets"}]}}
    doc = r.build({"sesv2": model("rest-json", "2019-09-27", ListEmailIdentities=("POST", "/v2/email/list-identities"),
                                  ListConfigurationSets=("POST", "/v2/email/list-configuration-sets"),
                                  CreateEmailIdentity=("POST", "/v2/email/identities"))},
                 "botocore test", legacy={"sesv2": held})
    operations = doc["models"]["sesv2"]["operations"]
    assert operations["ListEmailIdentities"] == {
        "method": "POST", "requestUri": "/v2/email/list-identities",
        "alternatives": [{"method": "GET", "requestUri": "/v2/email/identities", "located": {}}]}
    assert operations["ListConfigurationSets"] == {
        "method": "POST", "requestUri": "/v2/email/list-configuration-sets",
        "alternatives": [{"method": "GET", "requestUri": "/v2/email/configuration-sets", "located": {}}]}
    assert "alternatives" not in operations["CreateEmailIdentity"]
    assert doc["models"]["sesv2"]["legacyRoutes"] == {**held, "retrieved": ""}
    assert json.loads(r.render(doc)) == doc


def test_a_legacy_route_of_the_operations_own_method_says_nothing_but_its_path():
    held = {"release": "1.43.104", "routes": {"ListContactLists": [{"method": "GET",
                                                                   "requestUri": "/v2/email/contact-lists"}]}}
    doc = r.build({"sesv2": model("rest-json", "2019-09-27",
                                  ListContactLists=("GET", "/v2/email/current-contact-lists"))},
                 "test", legacy={"sesv2": held})
    assert doc["models"]["sesv2"]["operations"]["ListContactLists"]["alternatives"] == [
        {"requestUri": "/v2/email/contact-lists", "located": {}}]


def vendored_legacy(routes, release="1.43.104"):
    """The vendored file holding `routes` as the legacy routes of sesv2, read from `release`."""
    block = {"release": release, "routes": routes, "retrieved": "2026-11-30"}
    return json.dumps({"models": {"sesv2": {"credentialScope": "ses", "apiVersion": "2019-09-27",
                                            "legacyRoutes": block, "operations": {}}}})


def test_a_vendored_legacy_route_that_names_no_absolute_path_or_an_unknown_method_is_refused():
    # The vendored block is where a legacy route is checked: build_legacy reads routes from a botocore model, which
    # gives no other, so no second copy of these checks is kept where it hands them to the generator.
    sesv2 = {"sesv2": model("rest-json", "2019-09-27", ListEmailIdentities=("POST", "/v2/email/list-identities"))}
    refused = [[{"method": "GET", "requestUri": "v2/email/identities"}],
               [{"method": "FETCH", "requestUri": "/v2/email/identities"}], []]
    for routes in refused:
        with pytest.raises(SystemExit, match="no method a REST request carries or no absolute path"):
            r.carried_legacy(vendored_legacy({"ListEmailIdentities": routes}), sesv2)


def test_a_vendored_legacy_route_naming_no_operation_of_the_model_is_refused():
    # An operation the model stopped serving leaves its legacy route stale: the regeneration says so.
    sesv2 = {"sesv2": model("rest-json", "2019-09-27", ListEmailIdentities=("POST", "/v2/email/list-identities"))}
    with pytest.raises(SystemExit, match="sesv2 holds no operation the legacy routes name"):
        r.carried_legacy(vendored_legacy({"ListIdentities": [{"method": "GET",
                                                              "requestUri": "/v2/email/identities"}]}), sesv2)
    with pytest.raises(SystemExit, match="no operation-to-routes object"):
        r.carried_legacy(vendored_legacy([]), sesv2)


def sesv2_at(release, operations):
    """A fetch giving botocore `release`'s sesv2 model with `operations`, each its method and request URI, reading
    the model from that release's own tag and recording the URL it was asked for."""
    modelled = {name: {"http": {"method": method, "requestUri": uri}} for name, (method, uri) in operations.items()}
    body = json.dumps({"metadata": {"protocol": "rest-json", "apiVersion": "2019-09-27"}, "operations": modelled})

    def fetch(url):
        fetch.asked.append(url)
        return body.encode("utf-8")

    fetch.asked = []
    return fetch


def test_legacy_routes_are_read_from_the_release_and_only_an_operation_that_moved_is_one():
    # Nothing names a route: the release's model gives each operation's route, and only an operation whose route the
    # two models disagree on takes the older one as its legacy route.
    current = model("rest-json", "2019-09-27", ListEmailIdentities=("POST", "/v2/email/list-identities"),
                    ListConfigurationSets=("POST", "/v2/email/list-configuration-sets"),
                    CreateEmailIdentity=("POST", "/v2/email/identities"), GetEmailIdentity=("GET", "/x"))
    older_model = sesv2_at("1.43.104", {
        "ListEmailIdentities": ("GET", "/v2/email/identities"),
        "ListConfigurationSets": ("GET", "/v2/email/configuration-sets"),
        "CreateEmailIdentity": ("POST", "/v2/email/identities"),
        "GetEmailIdentity": ("GET", "/x"),
        "DeleteEmailIdentity": ("DELETE", "/v2/email/identities/{EmailIdentity}")})
    older = r.build_legacy("sesv2", "1.43.104", current, older_model)
    assert older["release"] == "1.43.104"
    assert older["routes"] == {
        "ListEmailIdentities": [{"method": "GET", "requestUri": "/v2/email/identities"}],
        "ListConfigurationSets": [{"method": "GET", "requestUri": "/v2/email/configuration-sets"}]}
    assert older_model.asked == ["https://raw.githubusercontent.com/boto/botocore/1.43.104/botocore/data/sesv2/"
                                 "2019-09-27/service-2.json"]


def test_a_gzipped_model_of_the_release_is_read_all_the_same():
    current = model("rest-json", "2019-09-27", ListEmailIdentities=("POST", "/v2/email/list-identities"))
    body = json.dumps({"metadata": {"protocol": "rest-json", "apiVersion": "2019-09-27"},
                      "operations": {"ListEmailIdentities": {"http": {"method": "GET",
                                                                      "requestUri": "/v2/email/identities"}}}})
    gzipped = r.build_legacy("sesv2", "1.43.104", current, lambda url: gzip.compress(body.encode("utf-8")))
    assert gzipped["routes"] == {"ListEmailIdentities": [{"method": "GET", "requestUri": "/v2/email/identities"}]}


def test_a_release_holding_no_model_or_no_json_of_it_is_refused():
    current = model("rest-json", "2019-09-27", ListEmailIdentities=("POST", "/v2/email/list-identities"))
    with pytest.raises(SystemExit, match="holds no sesv2 model"):
        r.build_legacy("sesv2", "1.43.104", current, raising(OSError("404 Not Found")))
    with pytest.raises(SystemExit, match="no JSON model"):
        r.build_legacy("sesv2", "1.43.104", current, lambda url: b"not json")


def raising(error):
    def fetch(url):
        raise error
    return fetch


def test_carried_legacy_keeps_the_vendored_routes_of_the_named_release():
    sesv2 = {"sesv2": model("rest-json", "2019-09-27", ListEmailIdentities=("POST", "/v2/email/list-identities"))}
    routes = {"ListEmailIdentities": [{"method": "GET", "requestUri": "/v2/email/identities"}]}
    assert r.carried_legacy(vendored_legacy(routes), sesv2) == {
        "sesv2": {"release": "1.43.104", "routes": routes, "retrieved": "2026-11-30"}}
    with pytest.raises(SystemExit, match="read from botocore 1.43.103, not 1.43.104"):
        r.carried_legacy(vendored_legacy(routes, "1.43.103"), sesv2)
    without = json.dumps({"models": {"sesv2": {"credentialScope": "ses", "apiVersion": "2019-09-27",
                                               "operations": {}}}})
    with pytest.raises(SystemExit, match="no legacy routes of sesv2"):
        r.carried_legacy(without, sesv2)


def test_verify_legacy_compares_the_vendored_routes_with_the_release():
    current = model("rest-json", "2019-09-27", ListEmailIdentities=("POST", "/v2/email/list-identities"))
    vendored = {"sesv2": {"credentialScope": "ses", "apiVersion": "2019-09-27", "operations": {}, "legacyRoutes": {
        "release": "1.43.104", "retrieved": "2026-11-30",
        "routes": {"ListEmailIdentities": [{"method": "GET", "requestUri": "/v2/email/identities"}]}}}}
    same = sesv2_at("1.43.104", {"ListEmailIdentities": ("GET", "/v2/email/identities")})
    assert r.verify_legacy(vendored, {"sesv2": current}, same) == 0
    kept = sesv2_at("1.43.104", {"ListEmailIdentities": ("POST", "/v2/email/list-identities")})
    assert r.verify_legacy(vendored, {"sesv2": current}, kept) == 1


def test_a_label_its_controller_lets_span_slashes_keeps_the_models_one_segment():
    # API Gateway v2's controller serves /v2/tags/{resourceArn: .+} and EKS's its access entries under
    # {principalArn: .+}, so an ARN sent unencoded reaches them; the routes keep the model's labels all the same, and
    # IAM matches such a request on the values the router gave the path parameters (IamRestRoutes).
    doc = r.build({"apigatewayv2": model("rest-json", "2018-11-29", TagResource=("POST", "/v2/tags/{resource-arn}")),
                   "eks": model("rest-json", "2017-11-01",
                                DescribeAccessEntry=("GET", "/clusters/{name}/access-entries/{principalArn}"))}, "test")
    assert doc["models"]["apigatewayv2"]["operations"]["TagResource"] == {"method": "POST",
                                                                          "requestUri": "/v2/tags/{resource-arn}"}
    assert doc["models"]["eks"]["operations"]["DescribeAccessEntry"] == {
        "method": "GET", "requestUri": "/clusters/{name}/access-entries/{principalArn}"}


PAGE = "https://docs.aws.amazon.com/glue/latest/dg/iceberg-rest-apis.html"
SPEC = "https://github.com/apache/iceberg/blob/apache-iceberg-1.6.1/open-api/rest-catalog-open-api.yaml"
RAW = "https://raw.githubusercontent.com/apache/iceberg/apache-iceberg-1.6.1/open-api/rest-catalog-open-api.yaml"
FORBIDDEN = ["      responses:", "        403:", "          $ref: '#/components/responses/ForbiddenResponse'"]
COMPONENTS = [
    "components:",
    "  responses:",
    "    ForbiddenResponse:",
    "      description: Forbidden. Authenticated user does not have the necessary permissions.",
    "      content:",
    "        application/json:",
    "          schema:",
    "            $ref: '#/components/schemas/IcebergErrorResponse'",
    "  schemas:",
    "    ErrorModel:",
    "      type: object",
    "      required:",
    "        - message",
    "        - type",
    "        - code",
    "    IcebergErrorResponse:",
    "      type: object",
    "      required:",
    "        - error",
    "      properties:",
    "        error:",
    "          $ref: '#/components/schemas/ErrorModel'",
]
DEFINITION_LINES = [
    "paths:",
    "  /v1/config:",
    "    get:",
    "      operationId: getConfig",
    *FORBIDDEN,
    "  /v1/{prefix}/namespaces:",
    "    parameters:",
    "      - $ref: '#/components/parameters/prefix'",
    "    get:",
    "      operationId: listNamespaces",
    *FORBIDDEN,
    "  /v1/{prefix}/namespaces/{namespace}:",
    "    get:",
    "      operationId: loadNamespaceMetadata",
    *FORBIDDEN,
    "    delete:",
    "      operationId: dropNamespace",
    *FORBIDDEN,
    "  /v1/{prefix}/namespaces/{namespace}/tables:",
    "    post:",
    "      operationId: createTable",
    *FORBIDDEN,
    "  /v1/{prefix}/namespaces/{namespace}/tables/{table}:",
    "    get:",
    "      operationId: loadTable",
    *FORBIDDEN,
    "    head:",
    "      operationId: tableExists",
    *FORBIDDEN,
    *COMPONENTS,
]
# The line of each operation's method key, the line its definition link anchors.
LINE = {line.split(": ", 1)[1]: number - 1 for number, line in enumerate(DEFINITION_LINES, 1)
        if line.startswith("      operationId: ")}


def operation_table(name: str, kind: str, path: str, action: str, event: str, line: int,
                    spec: str = SPEC) -> str:
    rows = [("Operation name", name), ("Type", kind), ("REST path", path), ("IAM action", action),
            ("Lake Formation permissions", "ALL"), ("CloudTrail event", event),
            ("Open API definition", f'<a href="{spec}#L{line}">{spec}#L{line}</a>')]
    return "<table><tbody>" + "".join(f"<tr><td>{key}</td><td>{value}</td></tr>" for key, value in rows) \
        + "</tbody></table>"


def page(*tables: str) -> str:
    return "<html><body><table><tr><th>Access pattern</th><th>Prefix</th><th>Example</th></tr></table>" \
        + "".join(tables) + "</body></html>"


ICEBERG = "Iceberg REST Catalog API"
SERVED = page(
    operation_table("GetConfig", ICEBERG, "GET /iceberg/v1/config", "glue:GetCatalog", "glue:GetCatalog", LINE["getConfig"]),
    operation_table("ListNamespaces", ICEBERG, "GET/iceberg/v1/catalogs/{catalog}/namespaces", "glue:GetDatabase",
                    "glue:GetDatabase", LINE["listNamespaces"]),
    operation_table("LoadNamespaceMetadata", ICEBERG, "GET/iceberg/v1/catalogs/{catalog}/namespaces/{ns}",
                    "glue:GetDatabase", "glue:GetDatabase", LINE["loadNamespaceMetadata"]),
    operation_table("DeleteNamespace", ICEBERG, "DELETE/iceberg/v1/catalogs/{catalog}/namespces/{ns}",
                    "glue:DeleteDatabase", "glue:DeleteDatabase", LINE["dropNamespace"]),
    operation_table("CreateTable", ICEBERG, "GET /iceberg/v1/catalogs/{catalog}/namespaces/{ns}/tables",
                    "glue:CreateTable", "glue:CreateTable", LINE["createTable"]),
    operation_table("CreateTable", "AWS Glue extensions API",
                    "POST/extensions/v1/catalogs/{catalog}/namespaces/{ns}/tables", "glue:CreateTable",
                    "glue:CreateTable", 107,
                    "https://github.com/awslabs/glue-extensions-for-iceberg/blob/main/glue-extensions-api.yaml"),
    operation_table("LoadTable", ICEBERG, "GET /iceberg/v1/catalogs/{catalog}/namespaces/{ns}/tables/{table}",
                    "glue:GetTable", "glue:GetTable", LINE["loadTable"]),
    operation_table("TableExists", ICEBERG, "HEAD/iceberg/v1/catalogs/{catalog}/namespaces/{ns}/tables/{table}",
                    "glue:GetTable", "glue:GetTable", LINE["tableExists"]),
)
GLUE = {"page": PAGE, "type": ICEBERG}


@pytest.fixture
def glue(monkeypatch, tmp_path):
    """Glue's endpoint as `DOCUMENTED` gives it, its translations read from a file the generated model names relative
    to the repository, here the test's own directory: none, until a test writes some."""
    monkeypatch.setattr(r, "REPO_ROOT", tmp_path)
    translations = tmp_path / "glue-iceberg-rest-translations.json"
    translations.write_text(json.dumps({"labels": {}, "bodies": {}, "requests": {}}), encoding="utf-8")
    return {**GLUE, "translations": translations}


def fetcher(pages: dict[str, str]):
    def fetch(url: str) -> str:
        return pages[url]
    return fetch


def test_a_documented_endpoint_takes_each_rows_route_from_the_definition_it_links_under_the_pages_prefix(glue):
    model = r.build_documented(glue, fetcher({PAGE: SERVED, RAW: "\n".join(DEFINITION_LINES)}))

    assert model["credentialScope"] == "glue"
    assert model["apiVersion"] == "apache-iceberg-1.6.1"
    assert model["operations"] == {
        "CreateTable": {"method": "POST", "requestUri": "/iceberg/v1/catalogs/{catalog}/namespaces/{namespace}/tables"},
        "DeleteDatabase": {"method": "DELETE", "requestUri": "/iceberg/v1/catalogs/{catalog}/namespaces/{namespace}"},
        "GetCatalog": {"method": "GET", "requestUri": "/iceberg/v1/config"},
        # Rows of one operation are its route, in the page's order, and its alternatives, with their own method.
        "GetDatabase": {"method": "GET", "requestUri": "/iceberg/v1/catalogs/{catalog}/namespaces",
                        "alternatives": [{"requestUri": "/iceberg/v1/catalogs/{catalog}/namespaces/{namespace}",
                                          "located": {}}]},
        "GetTable": {"method": "GET", "requestUri": "/iceberg/v1/catalogs/{catalog}/namespaces/{namespace}/tables/{table}",
                     "alternatives": [{"method": "HEAD", "requestUri":
                                       "/iceberg/v1/catalogs/{catalog}/namespaces/{namespace}/tables/{table}",
                                       "located": {}}]},
    }
    # The page's misspelt segment and wrong method give way to the definition the row links, and are recorded.
    assert model["documented"]["page"] == PAGE
    assert model["documented"]["definitions"] == [RAW]
    assert model["documented"]["pageDiffers"] == [
        "DeleteNamespace: the page gives DELETE/iceberg/v1/catalogs/{catalog}/namespces/{ns}, its definition "
        "DELETE /v1/{prefix}/namespaces/{namespace}",
        "CreateTable: the page gives GET /iceberg/v1/catalogs/{catalog}/namespaces/{ns}/tables, its definition "
        "POST /v1/{prefix}/namespaces/{namespace}/tables",
    ]
    # A refused request is answered as the definition answers a 403: its ErrorModel, wrapped in `error`.
    assert model["documented"]["accessDenied"] == {"status": 403, "response": "ForbiddenResponse",
                                                   "errorWrapperMember": "error"}


def test_a_documented_endpoint_whose_operations_answer_a_403_otherwise_or_not_at_all_is_refused(glue):
    definition = "\n".join(DEFINITION_LINES)
    # An operation the page serves that answers no 403 leaves a refusal of it unanswered.
    unanswered = definition.replace("      operationId: tableExists\n" + "\n".join(FORBIDDEN),
                                    "      operationId: tableExists")
    with pytest.raises(SystemExit, match="answers no 403"):
        r.build_documented(glue, fetcher({PAGE: SERVED, RAW: unanswered}))
    # Two responses for one refusal give it no one shape.
    other = definition.replace("      operationId: tableExists\n" + "\n".join(FORBIDDEN),
                               "      operationId: tableExists\n" + "\n".join(FORBIDDEN).replace(
                                   "ForbiddenResponse", "OtherForbiddenResponse")).replace(
        "  schemas:", "\n".join(COMPONENTS[2:8]).replace("ForbiddenResponse", "OtherForbiddenResponse")
        + "\n  schemas:")
    with pytest.raises(SystemExit, match="more than one response"):
        r.build_documented(glue, fetcher({PAGE: SERVED, RAW: other}))
    # A wrapper whose error lacks a member a refusal fills is not the specification's ErrorModel.
    untyped = definition.replace("        - type\n", "")
    with pytest.raises(SystemExit, match="does not wrap an error requiring message, type, code"):
        r.build_documented(glue, fetcher({PAGE: SERVED, RAW: untyped}))


def test_a_row_whose_iam_action_is_not_its_cloudtrail_event_is_refused(glue):
    served = page(operation_table("ListNamespaces", ICEBERG, "GET/iceberg/v1/catalogs/{catalog}/namespaces",
                                  "glue:GetDatabases", "glue:GetDatabase", LINE["listNamespaces"]))
    with pytest.raises(SystemExit, match="is not its CloudTrail event"):
        r.build_documented(glue, fetcher({PAGE: served, RAW: "\n".join(DEFINITION_LINES)}))


def test_a_documented_endpoint_is_authorized_under_the_one_namespace_its_rows_iam_actions_share(glue):
    # The page's rows give glue actions, so the endpoint is checked under glue.
    documented = r.build_documented(glue, fetcher({PAGE: SERVED, RAW: "\n".join(DEFINITION_LINES)}))
    assert documented["credentialScope"] == "glue"
    # Rows giving actions of two namespaces name no one scope, and are refused.
    served = page(operation_table("GetConfig", ICEBERG, "GET /iceberg/v1/config", "glue:GetCatalog",
                                  "glue:GetCatalog", LINE["getConfig"]),
                  operation_table("ListNamespaces", ICEBERG, "GET/iceberg/v1/catalogs/{catalog}/namespaces",
                                  "lakeformation:GetDatabase", "lakeformation:GetDatabase", LINE["listNamespaces"]))
    with pytest.raises(SystemExit, match="IAM actions of more than one namespace"):
        r.build_documented(glue, fetcher({PAGE: served, RAW: "\n".join(DEFINITION_LINES)}))


def test_a_link_that_anchors_no_method_or_a_page_with_no_row_of_the_type_is_refused(glue):
    served = page(operation_table("ListNamespaces", ICEBERG, "GET/iceberg/v1/catalogs/{catalog}/namespaces",
                                  "glue:GetDatabase", "glue:GetDatabase", LINE["listNamespaces"] + 1))
    with pytest.raises(SystemExit, match="does not anchor an operation's method"):
        r.build_documented(glue, fetcher({PAGE: served, RAW: "\n".join(DEFINITION_LINES)}))
    with pytest.raises(SystemExit, match="documents no operation"):
        r.build_documented(glue, fetcher({PAGE: page(), RAW: ""}))


def test_check_carries_the_documented_routes_over_and_verify_compares_them_with_the_page(tmp_path, monkeypatch, glue):
    monkeypatch.setattr(r, "DOCUMENTED", {"glue-iceberg-rest": glue})
    monkeypatch.setattr(r, "ROUTED", {})
    monkeypatch.setattr(r, "LEGACY", {})
    for name in ("lambda", "s3"):
        directory = tmp_path / "data" / name / "2020-01-01"
        directory.mkdir(parents=True)
        with gzip.open(directory / "service-2.json.gz", "wt", encoding="utf-8") as f:
            json.dump(model("rest-json", "2020-01-01", Ping=("GET", "/ping")), f)
    output = tmp_path / "rest-routes.json"
    data = ["--botocore-data", str(tmp_path / "data"), "--output", str(output)]
    documented = r.build_documented(glue, fetcher({PAGE: SERVED, RAW: "\n".join(DEFINITION_LINES)}))

    # A regeneration with no vendored routes of the endpoint cannot read them offline.
    with pytest.raises(SystemExit, match="--fetch-documented"):
        r.main(data)
    output.write_text(r.render(r.build({}, "test", {"glue-iceberg-rest": documented})), encoding="utf-8")
    assert r.main(data) == 0
    assert json.loads(output.read_text(encoding="utf-8"))["models"]["glue-iceberg-rest"] == documented
    assert r.main(data + ["--check"]) == 0

    vendored = r.carried_documented(output.read_text(encoding="utf-8"))
    assert r.verify_documented(vendored, fetcher({PAGE: SERVED, RAW: "\n".join(DEFINITION_LINES)})) == 0
    moved = SERVED.replace("glue:GetCatalog", "glue:GetCatalogs")
    assert r.verify_documented(vendored, fetcher({PAGE: moved, RAW: "\n".join(DEFINITION_LINES)})) == 1
    fewer = SERVED.replace(
        operation_table("TableExists", ICEBERG, "HEAD/iceberg/v1/catalogs/{catalog}/namespaces/{ns}/tables/{table}",
                        "glue:GetTable", "glue:GetTable", LINE["tableExists"]), "")
    assert r.verify_documented(vendored, fetcher({PAGE: fewer, RAW: "\n".join(DEFINITION_LINES)})) == 1


RESPONSES_PAGE = "https://docs.aws.amazon.com/bedrock/latest/userguide/inference-responses-api.html"
MANAGED_AGENTS_PAGE = ("https://docs.aws.amazon.com/bedrock/latest/userguide/"
                       "claude-managed-agents-bedrock-api-reference.html")


def responses_source(**changed: dict) -> dict:
    """A file the Responses API's fetcher vendors: its base URL, its routes and the stored-response ones' actions."""
    stored = [{"method": "GET", "path": "/openai/v1/responses/{id}", "action": "bedrock:GetInvoke"},
              {"method": "POST", "path": "/openai/v1/responses/{id}/cancel", "action": "bedrock:CancelInvoke"},
              {"method": "DELETE", "path": "/openai/v1/responses/{id}", "action": "bedrock:DeleteInvoke"}]
    return {
        "_source": {"page": RESPONSES_PAGE},
        "endpoint": {"endpointPrefix": "bedrock-runtime", "path": "/openai/v1"},
        "routes": [{"method": "POST", "path": "/openai/v1/responses", "said": "create a response."}],
        "authorized": {"on": "project", "routes": changed.get("routes", stored)},
        "project": {"id": "default"},
    }


def bedrock_models() -> dict[str, dict]:
    """Botocore's two Bedrock models, both signed for bedrock: the control plane's and the runtime's."""
    return {"bedrock": signed(model("rest-json", "2023-04-20", ListFoundationModels=("GET", "/foundation-models")),
                              "bedrock"),
            "bedrock-runtime": signed(model("rest-json", "2023-09-30", Converse=("POST", "/model/{modelId}/converse")),
                                      "bedrock-runtime", "bedrock")}


def test_a_routed_endpoint_is_an_operation_per_authorized_route_under_the_scope_of_the_model_serving_it():
    routed = r.build_routed(responses_source(), bedrock_models(), Path("/elsewhere/bedrock-responses-routes.json"))

    assert routed == {
        "credentialScope": "bedrock",
        "documented": {"page": RESPONSES_PAGE, "routes": "/elsewhere/bedrock-responses-routes.json"},
        # Each named after its action, locating its label; the route creating a response, authorized as no action,
        # is left out.
        "operations": {"CancelInvoke": {"method": "POST", "requestUri": "/openai/v1/responses/{id}/cancel",
                                        "located": {"id": "{id}"}},
                       "DeleteInvoke": {"method": "DELETE", "requestUri": "/openai/v1/responses/{id}",
                                        "located": {"id": "{id}"}},
                       "GetInvoke": {"method": "GET", "requestUri": "/openai/v1/responses/{id}",
                                     "located": {"id": "{id}"}}},
    }
    # Its page gives it no API version, and the file names none.
    rendered = r.render(r.build(bedrock_models(), "test", {"bedrock-runtime-openai": routed}))
    entry = json.loads(rendered)["models"]["bedrock-runtime-openai"]
    assert "apiVersion" not in entry
    assert entry == routed


def test_a_routed_endpoint_whose_page_names_a_project_header_locates_it_on_every_route():
    source = {
        "_source": {"page": MANAGED_AGENTS_PAGE},
        "endpoint": {"endpointPrefix": "bedrock", "path": "/anthropic/v1"},
        "project": {"header": "anthropic-workspace-id", "default": {"id": "default"}},
        "authorized": {"routes": [
            {"method": "POST", "path": "/anthropic/v1/agents", "action": "bedrock:CreateAnthropicAgent"},
            {"method": "GET", "path": "/anthropic/v1/sessions/{id}/threads/{thread_id}",
             "action": "bedrock:GetAnthropicSessionThread"}]},
    }
    routed = r.build_routed(source, bedrock_models(), Path("/elsewhere/bedrock-managed-agents-routes.json"))

    # The bedrock endpoint is the control plane's model's, signed for bedrock; the header's `-` are no member's.
    assert routed["credentialScope"] == "bedrock"
    assert routed["operations"] == {
        "CreateAnthropicAgent": {"method": "POST", "requestUri": "/anthropic/v1/agents",
                                 "located": {"anthropic_workspace_id": "^anthropic-workspace-id"}},
        "GetAnthropicSessionThread": {"method": "GET", "requestUri": "/anthropic/v1/sessions/{id}/threads/{thread_id}",
                                      "located": {"anthropic_workspace_id": "^anthropic-workspace-id", "id": "{id}",
                                                  "thread_id": "{thread_id}"}}}


def managed_agents_tags(*paths: str) -> dict:
    return {
        "_source": {"page": MANAGED_AGENTS_PAGE},
        "endpoint": {"endpointPrefix": "bedrock", "path": "/anthropic/v1"},
        "project": {"header": "anthropic-workspace-id", "default": {"id": "default"}},
        "authorized": {"routes": []},
        "tags": {"rows": [{"name": "Tag an agent or session", "action": "bedrock:TagResource",
                           "routes": [{"method": "POST", "path": path} for path in paths]}]},
    }


def test_a_routed_tag_row_is_one_operation_whose_routes_each_locate_their_label_as_a_member_of_their_own():
    routed = r.build_routed(managed_agents_tags("/anthropic/v1/agents/{id}/tags", "/anthropic/v1/sessions/{id}/tags"),
                            bedrock_models(), Path("/elsewhere/bedrock-managed-agents-routes.json"))

    # The first route is the operation's, the other its alternative; each locates {id} by its collection, so the
    # resources of a request tell an agent's from a session's.
    assert routed["operations"] == {"TagResource": {
        "method": "POST", "requestUri": "/anthropic/v1/agents/{id}/tags",
        "located": {"agents_id": "{id}", "anthropic_workspace_id": "^anthropic-workspace-id"},
        "alternatives": [{"requestUri": "/anthropic/v1/sessions/{id}/tags",
                          "located": {"anthropic_workspace_id": "^anthropic-workspace-id", "sessions_id": "{id}"}}]}}


@pytest.mark.parametrize(("paths", "message"), [
    # A label of one of several routes after another label, and two routes locating a label alike.
    (("/anthropic/v1/agents/{id}/tags", "/anthropic/v1/sessions/{session}/{id}/tags"), "follows no literal segment"),
    (("/anthropic/v1/agents/{id}/tags", "/anthropic/v1/agents/{id}/labels"), "locate a label alike"),
])
def test_a_routed_tag_row_whose_routes_cannot_be_told_apart_is_refused(paths, message):
    with pytest.raises(SystemExit, match=message):
        r.build_routed(managed_agents_tags(*paths), bedrock_models(), Path("/elsewhere/routes.json"))


@pytest.mark.parametrize(("source", "models", "message"), [
    (responses_source(), {"bedrock": bedrock_models()["bedrock"]}, r"models \[\] serve, not one"),
    (responses_source(), {**bedrock_models(), "other": signed(model("rest-json", "2020-01-01"), "bedrock-runtime")},
     r"models \['bedrock-runtime', 'other'\] serve"),
    (responses_source(routes=[{"method": "GET", "path": "/openai/v1/responses/{id}", "action": "s3:GetObject"}]),
     bedrock_models(), "no route under /openai/v1 of its own action in bedrock"),
    (responses_source(routes=[{"method": "GET", "path": "/openai/v1/responses/{id}", "action": "bedrock:GetInvoke"},
                              {"method": "HEAD", "path": "/openai/v1/responses/{id}", "action": "bedrock:GetInvoke"}]),
     bedrock_models(), "no route under /openai/v1 of its own action"),
    (responses_source(routes=[{"method": "GET", "path": "/v1/responses/{id}", "action": "bedrock:GetInvoke"}]),
     bedrock_models(), "no route under /openai/v1"),
])
def test_a_routed_endpoint_no_one_model_serves_or_whose_routes_are_not_its_own_is_refused(source, models, message):
    with pytest.raises(SystemExit, match=message):
        r.build_routed(source, models, Path("/elsewhere/routes.json"))


AMP_ACTIONS_TABLE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_amp.html"
AMP_GUIDE = "https://docs.aws.amazon.com/prometheus/latest/userguide/"
SILENCE_PAGE = AMP_GUIDE + "AMP-APIReference-DeleteSilence.html"
QUERY = {"name": "QueryMetrics", "page": AMP_GUIDE + "AMP-APIReference-QueryMetrics.html", "action": "aps:QueryMetrics",
         "routes": [{"method": "GET", "path": "/workspaces/{workspaceId}/api/v1/query"},
                    {"method": "POST", "path": "/workspaces/{workspaceId}/api/v1/query_range"}]}
SILENCE = {"name": "DeleteAlertManagerSilence", "page": SILENCE_PAGE, "routes": [
    {"method": "DELETE", "path": "/workspaces/{workspaceId}/alertmanager/api/v2/silence/{silenceID}"}]}
SILENCE_LINK = {"aps:DeleteAlertManagerSilence": AMP_GUIDE + "AMP-APIReference-DeleteAlertManagerSilence.html"}


def prometheus_source(apis: list[dict] | None = None, unlinked: dict | None = None,
                      signing_name: str | None = "aps") -> dict:
    """A file the AMP Prometheus-compatible APIs' fetcher vendors: the endpoint, each API with the action the reference
    links to its page, and what no link joins."""
    endpoint = {"endpointPrefix": "aps-workspaces", "path": ""}
    if signing_name is not None:
        endpoint["signingName"] = signing_name
    return {"_source": {"page": AMP_ACTIONS_TABLE}, "endpoint": endpoint,
            "authorized": {"apis": [QUERY] if apis is None else apis},
            "unlinked": {"apis": [], "actions": {}} if unlinked is None else unlinked}


def amp_models() -> dict[str, dict]:
    """Botocore's amp model, the control plane, served on the aps endpoint and signed for aps."""
    return {"amp": signed(model("rest-json", "2020-08-01", DescribeWorkspace=("GET", "/workspaces/{workspaceId}")),
                          "aps")}


def test_a_routed_api_is_one_operation_of_its_routes_under_the_model_signing_for_the_name_its_endpoint_is_signed_for():
    routed = r.build_routed(prometheus_source(), amp_models(), Path("/elsewhere/aps-prometheus-routes.json"))

    # No model serves aps-workspaces; amp signs for aps. All of an API's routes are on the same resource, so each
    # locates its labels by their names.
    assert routed == {
        "credentialScope": "aps",
        "documented": {"page": AMP_ACTIONS_TABLE, "routes": "/elsewhere/aps-prometheus-routes.json"},
        "operations": {"QueryMetrics": {
            "method": "GET", "requestUri": "/workspaces/{workspaceId}/api/v1/query",
            "located": {"workspaceId": "{workspaceId}"},
            "alternatives": [{"method": "POST", "requestUri": "/workspaces/{workspaceId}/api/v1/query_range",
                              "located": {"workspaceId": "{workspaceId}"}}]}},
    }


@pytest.mark.parametrize(("source", "models", "message"), [
    # The page gives no signing name, or two models sign for the one it gives.
    (prometheus_source(signing_name=None), amp_models(), r"'aps-workspaces', which botocore models \[\] serve"),
    (prometheus_source(), {**amp_models(), "other": signed(model("rest-json", "2020-01-01"), "other", "aps")},
     r"'aps-workspaces' signed for 'aps', which botocore models \['amp', 'other'\] serve"),
    (prometheus_source(apis=[{**QUERY, "action": "amp:QueryMetrics"}]), amp_models(), "of its own action in aps"),
])
def test_a_routed_endpoint_no_one_model_signs_for_or_whose_apis_are_not_its_own_is_refused(source, models, message):
    with pytest.raises(SystemExit, match=message):
        r.build_routed(source, models, Path("/elsewhere/routes.json"))


MEASURED_SILENCE = ("aps:DeleteAlertManagerSilence",
                    f"the guide documents DeleteAlertManagerSilence on {SILENCE_PAGE}, and the reference's link for it "
                    f"lands on no page ({AMP_ACTIONS_TABLE})")


def test_an_api_left_unlinked_is_authorized_as_the_action_measured_for_its_page(monkeypatch):
    monkeypatch.setattr(r, "MEASURED_ROUTED", {("aps-prometheus", SILENCE_PAGE): MEASURED_SILENCE,
                                               ("other-endpoint", AMP_GUIDE + "x.html"): MEASURED_SILENCE})
    source = prometheus_source(unlinked={"apis": [SILENCE], "actions": SILENCE_LINK})

    measured = r.measured_routed("aps-prometheus", source)

    assert measured["authorized"]["apis"] == [QUERY, {**SILENCE, "action": "aps:DeleteAlertManagerSilence"}]
    assert source["authorized"]["apis"] == [QUERY]
    routed = r.build_routed(measured, amp_models(), Path("/elsewhere/aps-prometheus-routes.json"))
    assert routed["operations"]["DeleteAlertManagerSilence"] == {
        "method": "DELETE", "requestUri": "/workspaces/{workspaceId}/alertmanager/api/v2/silence/{silenceID}",
        "located": {"silenceID": "{silenceID}", "workspaceId": "{workspaceId}"}}
    # An endpoint leaving nothing unlinked, with no entry, is read as its file gives it.
    assert r.measured_routed("bedrock-runtime-openai", responses_source()) == responses_source()


@pytest.mark.parametrize(("measured", "unlinked", "message"), [
    ({("aps-prometheus", SILENCE_PAGE): ("aps:DeleteAlertManagerSilence", "the guide says so")},
     {"apis": [SILENCE], "actions": SILENCE_LINK}, "no link to its evidence"),
    # The reference's link has landed on the API's page, or the action is no longer linked to a page the guide lacks.
    ({("aps-prometheus", SILENCE_PAGE): MEASURED_SILENCE}, {"apis": [], "actions": SILENCE_LINK},
     "does not leave unlinked: take it out"),
    ({("aps-prometheus", SILENCE_PAGE): MEASURED_SILENCE}, {"apis": [SILENCE], "actions": {}},
     "gives no link landing on no API's page: take it out"),
    # An API left unlinked that nothing authorizes.
    ({}, {"apis": [SILENCE], "actions": SILENCE_LINK}, "which no action authorizes"),
])
def test_a_measured_routed_entry_the_vendored_file_does_not_bear_out_or_an_api_left_unchecked_is_refused(
        monkeypatch, measured, unlinked, message):
    monkeypatch.setattr(r, "MEASURED_ROUTED", measured)
    with pytest.raises(SystemExit, match=message):
        r.measured_routed("aps-prometheus", prometheus_source(unlinked=unlinked))


def test_every_measured_routed_entry_authorizes_an_api_its_endpoints_vendored_file_leaves_unlinked():
    sources = r.routed_sources()

    for (name, page), (action, evidence) in r.MEASURED_ROUTED.items():
        authorized = [api for api in sources[name]["authorized"]["apis"] if api["page"] == page]
        assert [api["action"] for api in authorized] == [action]
        assert page in evidence


def test_a_regeneration_reads_a_routed_endpoint_from_its_vendored_file_and_check_finds_it_stale(tmp_path,
                                                                                               monkeypatch):
    vendored = tmp_path / "bedrock-responses-routes.json"
    vendored.write_text(json.dumps(responses_source()), encoding="utf-8")
    monkeypatch.setattr(r, "DOCUMENTED", {})
    monkeypatch.setattr(r, "ROUTED", {"bedrock-runtime-openai": vendored})
    monkeypatch.setattr(r, "LEGACY", {})
    for name, model_doc in bedrock_models().items():
        directory = tmp_path / "data" / name / model_doc["metadata"]["apiVersion"]
        directory.mkdir(parents=True)
        with gzip.open(directory / "service-2.json.gz", "wt", encoding="utf-8") as f:
            json.dump(model_doc, f)
    output = tmp_path / "rest-routes.json"
    data = ["--botocore-data", str(tmp_path / "data"), "--output", str(output)]

    assert r.main(data) == 0
    routed = json.loads(output.read_text(encoding="utf-8"))["models"]["bedrock-runtime-openai"]
    assert routed["operations"]["GetInvoke"] == {"method": "GET", "requestUri": "/openai/v1/responses/{id}",
                                                 "located": {"id": "{id}"}}
    assert r.main(data + ["--check"]) == 0
    # The page moves a route: the vendored file, read offline, no longer gives the generated one.
    vendored.write_text(json.dumps(responses_source(routes=[
        {"method": "GET", "path": "/openai/v1/responses/{id}/stored", "action": "bedrock:GetInvoke"}])),
        encoding="utf-8")
    assert r.main(data + ["--check"]) == 1


def test_vendored_documented_routes_read_from_another_page_or_malformed_are_refused(monkeypatch, glue):
    monkeypatch.setattr(r, "DOCUMENTED", {"glue-iceberg-rest": glue})
    documented = r.build_documented(glue, fetcher({PAGE: SERVED, RAW: "\n".join(DEFINITION_LINES)}))
    elsewhere = json.loads(json.dumps(documented))
    elsewhere["documented"]["page"] = "https://example.com/other.html"
    with pytest.raises(SystemExit, match="are not read from"):
        r.carried_documented(r.render(r.build({}, "test", {"glue-iceberg-rest": elsewhere})))
    malformed = json.loads(json.dumps(documented))
    malformed["operations"]["GetCatalog"] = {"method": "FETCH", "requestUri": "/iceberg/v1/config"}
    with pytest.raises(SystemExit, match="malformed"):
        r.carried_documented(r.render(r.build({}, "test", {"glue-iceberg-rest": malformed})))


S3TABLES_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-integrating-open-source.html"
S3TABLES_SPEC = "https://github.com/apache/iceberg/blob/main/open-api/rest-catalog-open-api.yaml"
S3TABLES_RAW = "https://raw.githubusercontent.com/apache/iceberg/main/open-api/rest-catalog-open-api.yaml"
S3TABLES_COLUMNS = {"operation": "Iceberg REST operation", "path": "REST path", "actions": "S3 Tables IAM action",
                    "events": "CloudTrail EventName"}


def shared(*entries: str) -> list[str]:
    """The parameters every operation of a path takes, each named by its entry among the specification's."""
    return ["    parameters:", *(f"      - $ref: '#/components/parameters/{entry}'" for entry in entries)]


def body(schema: str) -> list[str]:
    """An operation's JSON request body, the specification's schema component `schema`."""
    return ["      requestBody:", "        content:", "          application/json:", "            schema:",
            f"              $ref: '#/components/schemas/{schema}'"]


# Glue's definition with the bodies its creates send: a namespace as a Namespace, a table by its name.
GLUE_BODIES = "\n".join(DEFINITION_LINES).replace(
    "  /v1/{prefix}/namespaces/{namespace}:\n",
    "\n".join(["    post:", "      operationId: createNamespace", *FORBIDDEN, *body("CreateNamespaceRequest"),
               "  /v1/{prefix}/namespaces/{namespace}:", ""])).replace(
    "      operationId: createTable\n", "\n".join(["      operationId: createTable", *body("CreateTableRequest"), ""])
).replace("  schemas:\n", "\n".join([
    "  schemas:", "    Namespace:", "      type: array", "    CreateNamespaceRequest:", "      properties:",
    "        namespace:", "          $ref: '#/components/schemas/Namespace'", "    CreateTableRequest:",
    "      properties:", "        name:", "          type: string", ""]))
GLUE_LINE = {line.split(": ", 1)[1]: number - 1 for number, line in enumerate(GLUE_BODIES.split("\n"), 1)
             if line.startswith("      operationId: ")}
GLUE_SERVED = page(
    operation_table("GetConfig", ICEBERG, "GET /iceberg/v1/config", "glue:GetCatalog", "glue:GetCatalog",
                    GLUE_LINE["getConfig"]),
    operation_table("ListNamespaces", ICEBERG, "GET/iceberg/v1/catalogs/{catalog}/namespaces", "glue:GetDatabase",
                    "glue:GetDatabase", GLUE_LINE["listNamespaces"]),
    operation_table("CreateNamespace", ICEBERG, "POST/iceberg/v1/catalogs/{catalog}/namespaces",
                    "glue:CreateDatabase", "glue:CreateDatabase", GLUE_LINE["createNamespace"]),
    operation_table("LoadNamespaceMetadata", ICEBERG, "GET/iceberg/v1/catalogs/{catalog}/namespaces/{ns}",
                    "glue:GetDatabase", "glue:GetDatabase", GLUE_LINE["loadNamespaceMetadata"]),
    operation_table("DeleteNamespace", ICEBERG, "DELETE/iceberg/v1/catalogs/{catalog}/namespaces/{ns}",
                    "glue:DeleteDatabase", "glue:DeleteDatabase", GLUE_LINE["dropNamespace"]),
    operation_table("CreateTable", ICEBERG, "POST /iceberg/v1/catalogs/{catalog}/namespaces/{ns}/tables",
                    "glue:CreateTable", "glue:CreateTable", GLUE_LINE["createTable"]),
    operation_table("LoadTable", ICEBERG, "GET /iceberg/v1/catalogs/{catalog}/namespaces/{ns}/tables/{table}",
                    "glue:GetTable", "glue:GetTable", GLUE_LINE["loadTable"]),
    operation_table("TableExists", ICEBERG, "HEAD/iceberg/v1/catalogs/{catalog}/namespaces/{ns}/tables/{table}",
                    "glue:GetTable", "glue:GetTable", GLUE_LINE["tableExists"]),
)


def part(name: str) -> dict:
    return {"part": name, "sent": []}


# Where an Iceberg request names its namespace and table, and the Glue members Apache Iceberg's Glue catalog gives
# them, as fetch_glue_iceberg_rest_translations.py vendors them.
GLUE_TRANSLATIONS = {
    "labels": {"namespace": part("namespace"), "table": part("name")},
    "bodies": {"CreateNamespaceRequest": {"namespace": part("namespace")},
               "CreateTableRequest": {"name": part("name")}},
    "requests": {
        "CreateDatabase": {"databaseInput.name": part("namespace")},
        "CreateTable": {"databaseName": part("namespace"), "tableInput.name": part("name")},
        "DeleteDatabase": {"name": part("namespace")},
        "GetDatabase": {"name": part("namespace")},
        "GetTable": {"databaseName": part("namespace"), "name": part("name")},
    },
}
GLUE_INPUTS = {
    "CreateDatabase": {"CatalogId", "DatabaseInput", "DatabaseInput.Name", "DatabaseInput.Description"},
    "CreateTable": {"CatalogId", "DatabaseName", "Name", "TableInput", "TableInput.Name"},
    "DeleteDatabase": {"CatalogId", "Name"},
    "GetDatabase": {"CatalogId", "Name"},
    "GetTable": {"CatalogId", "DatabaseName", "Name"},
}


def glue_inputs(scope: str, operation: str) -> set[str]:
    return GLUE_INPUTS.get(operation, set()) if scope == "glue" else set()


def build_glue(spec: dict, translations: dict = GLUE_TRANSLATIONS, members=glue_inputs) -> dict:
    Path(spec["translations"]).write_text(json.dumps(translations), encoding="utf-8")
    return r.build_documented(spec, fetcher({PAGE: GLUE_SERVED, RAW: GLUE_BODIES}), members)


def test_each_glue_route_locates_the_members_its_labels_or_body_name_the_namespace_and_table_as(glue):
    model = build_glue(glue)
    located = {operation: [route.get("located") for route in [entry, *entry.get("alternatives", [])]]
               for operation, entry in model["operations"].items()}

    assert located == {
        # A create names what it creates in its body, a namespace as `namespace` and a table by its `name`.
        "CreateDatabase": [{"DatabaseInput.Name": "body.namespace"}],
        "CreateTable": [{"DatabaseName": "{namespace}", "TableInput.Name": "body.name"}],
        "DeleteDatabase": [{"Name": "{namespace}"}],
        # An operation with no translation, or a route naming none of its parts, locates nothing.
        "GetCatalog": [None],
        "GetDatabase": [None, {"Name": "{namespace}"}],
        "GetTable": [{"DatabaseName": "{namespace}", "Name": "{table}"}] * 2,
    }
    assert model["documented"]["translations"] == "glue-iceberg-rest-translations.json"


@pytest.mark.parametrize("changed, refusal", [
    # A member the Glue catalog gives that botocore's request does not take.
    ({"members": lambda scope, operation: glue_inputs(scope, operation) - {"TableInput.Name"}},
     "is given tableInput.name, which botocore's request does not take"),
    # A part a route names in two labels.
    ({"translations": {**GLUE_TRANSLATIONS, "labels": {**GLUE_TRANSLATIONS["labels"], "catalog": part("namespace")}}},
     "names the namespace"),
    # A property the body's schema does not define.
    ({"translations": {**GLUE_TRANSLATIONS, "bodies": {"CreateTableRequest": {"title": part("name")}}}},
     "sends title, which the schema CreateTableRequest does not define"),
])
def test_a_glue_translation_the_specification_or_botocore_do_not_bear_out_is_refused(glue, changed, refusal):
    with pytest.raises(SystemExit, match=refusal):
        build_glue(glue, **changed)


# The Glue Developer Guide's catalog path parameter rows and AWS CLI commands, as fetch_glue_catalog_arns.py vendors
# them: the examples spell a nested catalog's `/` as `:`, keep the `:` after an account, and give `:` for no catalog
# ID.
CATALOG_IDS = {
    "catalogIds": [
        {"catalogId": "not required", "prefix": ":", "exampleRoute": "GET /v1/catalogs/:/namespaces"},
        {"catalogId": "accountID", "prefix": "accountID", "exampleRoute": "GET /v1/catalogs/111122223333/namespaces"},
        {"catalogId": "catalog1/catalog2", "prefix": "catalog1/catalog2",
         "exampleRoute": "GET /v1/catalogs/rmscatalog1:db1/namespaces"},
        {"catalogId": "accountId:catalog1/catalog2", "prefix": "accountId:catalog1/catalog2",
         "exampleRoute": "GET /v1/catalogs/123456789012:rmscatalog1:db1/namespaces"},
    ],
    "commands": [
        {"command": "create-database", "parameters": {"--region": "region",
                                                      "--catalog-id": "account-id:s3tablescatalog/my-catalog",
                                                      "--database-input": '{"Name": "my-database"}'}},
        {"command": "create-table", "parameters": {"--region": "region",
                                                   "--catalog-id": "account-id:s3tablescatalog/my-catalog",
                                                   "--database-name": "my-database"}},
    ],
}


def with_catalog_ids(spec: dict, source: dict = CATALOG_IDS) -> dict:
    path = Path(spec["translations"]).parent / "glue-catalog-arns.json"
    path.write_text(json.dumps(source), encoding="utf-8")
    return {**spec, "catalogIds": path}


def test_each_glue_route_naming_a_catalog_locates_the_member_the_cli_passes_a_catalog_id_to_there(glue):
    model = build_glue(with_catalog_ids(glue))
    located = {operation: [(route.get("located") or {}).get("CatalogId")
                           for route in [entry, *entry.get("alternatives", [])]]
               for operation, entry in model["operations"].items()}

    # Every route of an operation whose request takes CatalogId names it at {catalog}; the config route names none.
    assert located == {"CreateDatabase": ["{catalog}"], "CreateTable": ["{catalog}"], "DeleteDatabase": ["{catalog}"],
                       "GetCatalog": [None], "GetDatabase": ["{catalog}", "{catalog}"],
                       "GetTable": ["{catalog}", "{catalog}"]}
    # Its members stay where the translations put them, and the route's path comes before them.
    assert model["operations"]["GetTable"]["located"] == {"CatalogId": "{catalog}", "DatabaseName": "{namespace}",
                                                          "Name": "{table}"}
    assert list(model["operations"]["GetDatabase"]) == ["method", "requestUri", "located", "alternatives"]
    # A request naming none gives `:`; a catalog path's `/` is spelt `:`, the `:` after an account as it is.
    assert model["documented"]["spelled"] == {"catalog": {"absent": ":", "path": {"/": ":"}}}
    assert model["documented"]["catalogIds"] == "glue-catalog-arns.json"


def test_an_endpoint_with_no_catalog_ids_names_no_catalog(glue):
    model = build_glue(glue)
    assert "spelled" not in model["documented"] and "catalogIds" not in model["documented"]
    assert all("CatalogId" not in (route.get("located") or {}) for entry in model["operations"].values()
               for route in [entry, *entry.get("alternatives", [])])


def rows(**changed: str) -> dict:
    """The catalog ID rows with the example routes given in place of theirs, by the row's catalog ID style."""
    return {**CATALOG_IDS, "catalogIds": [{**row, "exampleRoute": changed.get(row["catalogId"], row["exampleRoute"])}
                                          for row in CATALOG_IDS["catalogIds"]]}


@pytest.mark.parametrize("source, refusal", [
    # A nested catalog's `/` spelt two ways.
    (rows(**{"catalog1/catalog2": "GET /v1/catalogs/rmscatalog1.db1/namespaces"}), "another number of catalogs"),
    (rows(**{"accountId:catalog1/catalog2": "GET /v1/catalogs/123456789012:rmscatalog1/db1/namespaces"}),
     "not at one label of a route"),
    # The `:` after an account spelt otherwise.
    (rows(**{"accountId:catalog1/catalog2": "GET /v1/catalogs/123456789012/rmscatalog1:db1/namespaces"}),
     "not at one label of a route"),
    # An example route at no route of the endpoint.
    (rows(**{"accountID": "GET /v1/warehouses/111122223333/namespaces"}), "not at one label of a route"),
    # No row for a request naming no catalog ID.
    ({**CATALOG_IDS, "catalogIds": CATALOG_IDS["catalogIds"][1:]}, "as a request naming none"),
])
def test_catalog_id_rows_the_routes_do_not_bear_out_are_refused(glue, source, refusal):
    with pytest.raises(SystemExit, match=refusal):
        build_glue(with_catalog_ids(glue, source))


def test_a_catalog_path_spelling_no_route_could_be_read_back_from_is_refused():
    routes = {"GetDatabase": {"method": "GET", "requestUri": "/iceberg/v1/catalogs/{catalog}/namespaces"}}
    assert r.catalog_id_spelling(CATALOG_IDS, routes, "src") == ("catalog", {"absent": ":", "path": {"/": ":"}})
    # The `:` after an account is no path's: kept, it spells nothing. Between two catalogs, `:` and `/` alike would
    # read back as one.
    alike = {**CATALOG_IDS, "catalogIds": [*CATALOG_IDS["catalogIds"], {
        "catalogId": "catalog1:catalog2", "exampleRoute": "GET /v1/catalogs/rmscatalog1:db1/namespaces"}]}
    with pytest.raises(SystemExit, match="spells a separator of a catalog's path two ways, or two alike"):
        r.catalog_id_spelling(alike, routes, "src")


def test_the_parameter_a_command_passes_a_catalog_id_to_is_the_one_styled_as_one():
    assert r.catalog_id_parameters(CATALOG_IDS, "src") == [("create-database", "--catalog-id"),
                                                           ("create-table", "--catalog-id")]
    # A command passing none is left out; one passing two, or a source of none, is refused.
    none = {**CATALOG_IDS, "commands": [{"command": "get-tables", "parameters": {"--database-name": "db"}},
                                        CATALOG_IDS["commands"][0]]}
    assert r.catalog_id_parameters(none, "src") == [("create-database", "--catalog-id")]
    two = {**CATALOG_IDS, "commands": [{"command": "create-database", "parameters": {
        "--catalog-id": "account-id:s3tablescatalog/my-catalog", "--parent": "account-id:s3tablescatalog/other"}}]}
    with pytest.raises(SystemExit, match="a catalog ID in each of"):
        r.catalog_id_parameters(two, "src")
    with pytest.raises(SystemExit, match="no AWS CLI command passing a catalog ID"):
        r.catalog_id_parameters({**CATALOG_IDS, "commands": none["commands"][:1]}, "src")


def test_a_cli_name_is_the_botocore_name_its_hyphens_and_case_aside():
    assert r.cli_named("create-table", ["CreateTable", "CreateTableOptimizer"]) == "CreateTable"
    assert r.cli_named("--catalog-id", ["CatalogId", "DatabaseName"]) == "CatalogId"
    assert r.cli_named("--catalog-id", ["CatalogID"]) == "CatalogID"
    assert r.cli_named("--catalog-id", ["Catalog"]) is None
    members = {"CreateDatabase": {"DatabaseInput"}, "CreateTable": {"CatalogId"}}
    with pytest.raises(SystemExit, match="which botocore's request of CreateDatabase does not take"):
        r.catalog_id_members(CATALOG_IDS, ["CreateDatabase", "CreateTable"], members.get, "src")
    assert r.catalog_id_members(CATALOG_IDS, ["CreateTable"], members.get, "src") == {"CreateTable": "CatalogId"}
    with pytest.raises(SystemExit, match="with no command of"):
        r.catalog_id_members(CATALOG_IDS, ["GetTable"], members.get, "src")


# The specification S3 Tables' page links, as Apache Iceberg's names its paths' labels: each path names the entries of
# its labels once, for all its operations, and GetConfig declares its `warehouse` query parameter in place. A commit
# names its table as a TableIdentifier, which a rename holds twice, and a namespace is a Namespace wherever it is.
S3TABLES_DEFINITION = "\n".join([
    "paths:",
    "  /v1/config:",
    "    get:",
    "      operationId: getConfig",
    *FORBIDDEN,
    "      parameters:",
    "        - name: warehouse",
    "          in: query",
    "          required: false",
    "  /v1/{prefix}/namespaces:",
    *shared("prefix"),
    "    get:",
    "      operationId: listNamespaces",
    *FORBIDDEN,
    "    post:",
    "      operationId: createNamespace",
    *FORBIDDEN,
    *body("CreateNamespaceRequest"),
    "  /v1/{prefix}/namespaces/{namespace}:",
    *shared("prefix", "namespace"),
    "    get:",
    "      operationId: loadNamespaceMetadata",
    *FORBIDDEN,
    "    delete:",
    "      operationId: dropNamespace",
    *FORBIDDEN,
    "  /v1/{prefix}/namespaces/{namespace}/tables:",
    *shared("prefix", "namespace"),
    "    post:",
    "      operationId: createTable",
    *FORBIDDEN,
    *body("CreateTableRequest"),
    "  /v1/{prefix}/namespaces/{namespace}/tables/{table}:",
    *shared("prefix", "namespace", "table"),
    "    get:",
    "      operationId: loadTable",
    *FORBIDDEN,
    "    post:",
    "      operationId: updateTable",
    *FORBIDDEN,
    *body("CommitTableRequest"),
    "    head:",
    "      operationId: tableExists",
    *FORBIDDEN,
    "  /v1/{prefix}/tables/rename:",
    *shared("prefix"),
    "    post:",
    "      operationId: renameTable",
    *FORBIDDEN,
    *body("RenameTableRequest"),
    *COMPONENTS,
    "    Namespace:",
    "      type: array",
    "      items:",
    "        type: string",
    "    TableIdentifier:",
    "      type: object",
    "      properties:",
    "        namespace:",
    "          $ref: '#/components/schemas/Namespace'",
    "        name:",
    "          type: string",
    "    CreateNamespaceRequest:",
    "      properties:",
    "        namespace:",
    "          $ref: '#/components/schemas/Namespace'",
    "        properties:",
    "          type: object",
    "    CreateTableRequest:",
    "      properties:",
    "        name:",
    "          type: string",
    "    CommitTableRequest:",
    "      properties:",
    "        identifier:",
    "          description: Table identifier to update",
    "          $ref: '#/components/schemas/TableIdentifier'",
    "        requirements:",
    "          type: array",
    "          items:",
    "            $ref: '#/components/schemas/TableRequirement'",
    "    RenameTableRequest:",
    "      properties:",
    "        source:",
    "          $ref: '#/components/schemas/TableIdentifier'",
    "        destination:",
    "          $ref: '#/components/schemas/TableIdentifier'",
    "  parameters:",
    "    prefix:",
    "      name: prefix",
    "      in: path",
    "    namespace:",
    "      name: namespace",
    "      in: path",
    "    table:",
    "      name: table",
    "      in: path",
])


def listed(*rows: tuple[str, str, str, str], root: str = "/iceberg", spec: str = S3TABLES_SPEC) -> str:
    """A page giving its endpoint's format and the specification it implements, and listing the operations in one
    table, its cells in code as the S3 User Guide sets them, with a brace in a span of its own."""
    heading = "".join(f"<th>{cell}</th>" for cell in S3TABLES_COLUMNS.values())
    body = "".join("<tr>" + "".join(f'<td><p><code class="code">{cell.replace("{", "<span>{</span>")}</code></p></td>'
                                    for cell in row) + "</tr>" for row in rows)
    return ("<html><body><p>The endpoint implements a set of standardized Iceberg REST APIs specified in the "
            f'<a href="{spec}" rel="noopener noreferrer" target="_blank"><span>Apache Iceberg REST Catalog Open API '
            "specification</span></a>.</p><p>S3 Tables Iceberg REST endpoints have the following format:</p>"
            '<pre class="programlisting"><div class="code-btn-container"></div><code class="nohighlight">'
            f"https://s3tables.&lt;REGION&gt;.amazonaws.com{root}</code></pre>"
            f"<table><thead><tr>{heading}</tr></thead>{body}</table></body></html>")


LISTED = listed(
    ("getConfig", "GET /v1/config", "s3tables:GetTableBucket", "s3tables:GetTableBucket"),
    ("listNamespaces", "GET /v1/{prefix}/namespaces", "s3tables:ListNamespaces", "s3tables:ListNamespaces"),
    ("loadNamespaceMetadata", "GET /v1/{prefix}/namespaces/{namespace}", "s3tables:GetNamespace",
     "s3tables:GetNamespace"),
    ("createTable", "POST /v1/{prefix}/namespaces/{namespace}/tables", "s3tables:CreateTable, s3tables:PutTableData",
     "s3tables:CreateTable, s3tables:PutObject"),
    ("loadTable", "GET /v1/{prefix}/namespaces/{namespace}/tables/{table}",
     "s3tables:GetTableMetadataLocation, s3tables:GetTableData",
     "s3tables:GetTableMetadataLocation, s3tables:GetObject"),
    ("tableExists", "HEAD /v1/{prefix}/namespaces/{namespace}/tables/{table}", "s3tables:GetTable",
     "s3tables:GetTable"),
    ("dropNamespace", "DELETE /v1/{prefix}/namespaces/{namespace}", "s3tables:DeleteNamespace",
     "s3tables:DeleteNamespace"),
)


def passed(*members: str) -> dict:
    """A value a check sends, passed as each of `members` to the S3 Tables requests it makes."""
    return {"value": "v", "passedAs": [{"call": "c", "member": member, "sent": "s"} for member in members]}


def sent(method: str, path: str, labels: dict | None = None, query: dict | None = None,
         body: dict | None = None) -> dict:
    return {"check": "check.py", "sent": "_rest(...)", "method": method, "path": path, "labels": labels or {},
            "query": query or {}, "body": body or {}}


# What AWS's checks send: the bucket's ARN as GetConfig's `warehouse` and in `{prefix}`, a namespace in
# `{namespace}`, and a table's name in `{table}`, which one check sends as a literal in its place.
EVIDENCE = {"root": "/iceberg", "requests": [
    sent("GET", "/v1/config", query={"warehouse": passed("tableBucketARN")}),
    sent("GET", "/v1/{prefix}/namespaces", {"prefix": passed("tableBucketARN")}),
    sent("GET", "/v1/{prefix}/namespaces/{namespace}/tables/{table}",
         {"prefix": passed("tableBucketARN"), "namespace": passed("namespace"), "table": passed("name")}),
    sent("GET", "/v1/{prefix}/namespaces/{namespace}/tables/other", {"prefix": passed("tableBucketARN"),
                                                                    "namespace": passed("namespace")}),
]}

# A commit naming its table in its body as well, as one of AWS's checks sends it.
COMMIT = sent("POST", "/v1/{prefix}/namespaces/{namespace}/tables/{table}",
              {"prefix": passed("tableBucketARN"), "namespace": passed("namespace"), "table": passed("name")},
              body={"identifier.namespace": passed("namespace"), "identifier.name": passed("name"),
                    "requirements.uuid": passed()})

# The members of each S3 Tables operation's request, as its botocore model gives them.
INPUTS = {
    "GetTableBucket": {"tableBucketARN"},
    "ListNamespaces": {"tableBucketARN", "prefix", "maxNamespaces"},
    "GetNamespace": {"tableBucketARN", "namespace"},
    "DeleteNamespace": {"tableBucketARN", "namespace"},
    "CreateTable": {"tableBucketARN", "namespace", "name", "format"},
    "GetTableMetadataLocation": {"tableBucketARN", "namespace", "name"},
    "GetTable": {"tableBucketARN", "namespace", "name", "tableArn"},
    "CreateNamespace": {"tableBucketARN", "namespace"},
    "UpdateTableMetadataLocation": {"tableBucketARN", "namespace", "name", "versionToken", "metadataLocation"},
    "RenameTable": {"tableBucketARN", "namespace", "name", "newNamespaceName", "newName"},
}


def inputs(scope: str, operation: str) -> set[str]:
    return INPUTS.get(operation, set()) if scope == "s3tables" else set()


S3TABLES_REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/s3tables/s3tables.json"


def reference(**types: list[str]) -> str:
    """The S3 Tables Service Reference document, giving each action the resource types it acts on."""
    return json.dumps({"Name": "s3tables", "Actions": [
        {"Name": name, "Resources": [{"Name": kind} for kind in kinds]} for name, kinds in types.items()]})


# What the Service Reference gives the actions the page lists after an operation's: a table, each.
REFERENCE = reference(CreateTable=["TableBucket"], PutTableData=["Table"], GetTableData=["Table"])


@pytest.fixture
def s3tables(monkeypatch, tmp_path):
    """The S3 Tables endpoint as `DOCUMENTED` gives it, its members read from `EVIDENCE` in a file the generated
    model names relative to the repository, here the test's own directory."""
    monkeypatch.setattr(r, "REPO_ROOT", tmp_path)
    evidence = tmp_path / "s3tables-iceberg-rest-members.json"
    evidence.write_text(json.dumps(EVIDENCE), encoding="utf-8")
    translations = tmp_path / "s3tables-iceberg-rest-translations.json"
    translations.write_text(json.dumps({"translations": []}), encoding="utf-8")
    return {"page": S3TABLES_PAGE, "columns": S3TABLES_COLUMNS, "members": evidence, "translations": translations}


def build_s3tables(spec: dict, page: str = LISTED, evidence: dict | None = None, members=inputs,
                   types: str = REFERENCE, translations: list | None = None) -> dict:
    """The model `build_tabulated` gives the endpoint, from the page, the specification, `evidence` in place of
    `EVIDENCE`, the operations' `members`, the Service Reference's `types` and the `translations` of its
    operations into S3 Tables'."""
    if evidence is not None:
        Path(spec["members"]).write_text(json.dumps(evidence), encoding="utf-8")
    if translations is not None:
        Path(spec["translations"]).write_text(json.dumps({"translations": translations}), encoding="utf-8")
    return r.build_tabulated(spec, fetcher({S3TABLES_PAGE: page, S3TABLES_RAW: S3TABLES_DEFINITION,
                                            S3TABLES_REFERENCE: types}), members)


def test_a_page_listing_its_operations_in_one_table_gives_each_its_first_actions_route_members_and_companions(
        s3tables):
    model = build_s3tables(s3tables)

    assert model["credentialScope"] == "s3tables"
    # The root is the path of the endpoint's format, and the API version the ref of the specification the page links.
    assert model["apiVersion"] == "main"
    namespace = {"namespace": "{namespace}", "tableBucketARN": "{prefix}"}
    table = {"name": "{table}", **namespace}
    assert model["operations"] == {
        # GetConfig names its bucket in its query, the others in their path, on every route whose label is the
        # specification's parameter the checks send it in: DeleteNamespace's though no check sends to its route.
        "GetTableBucket": {"method": "GET", "requestUri": "/iceberg/v1/config",
                           "located": {"tableBucketARN": "?warehouse"}},
        "ListNamespaces": {"method": "GET", "requestUri": "/iceberg/v1/{prefix}/namespaces",
                           "located": {"tableBucketARN": "{prefix}"}},
        "GetNamespace": {"method": "GET", "requestUri": "/iceberg/v1/{prefix}/namespaces/{namespace}",
                         "located": namespace},
        # The actions the page gives after the first, which every request of the route needs too, on resources of the
        # types the Service Reference gives them: CreateTable's PutTableData on a table, not its bucket.
        "CreateTable": {"method": "POST", "requestUri": "/iceberg/v1/{prefix}/namespaces/{namespace}/tables",
                        "located": namespace,
                        "companions": [{"action": "s3tables:PutTableData", "types": ["Table"]}]},
        "GetTableMetadataLocation": {"method": "GET",
                                     "requestUri": "/iceberg/v1/{prefix}/namespaces/{namespace}/tables/{table}",
                                     "located": table,
                                     "companions": [{"action": "s3tables:GetTableData", "types": ["Table"]}]},
        "GetTable": {"method": "HEAD", "requestUri": "/iceberg/v1/{prefix}/namespaces/{namespace}/tables/{table}",
                     "located": table},
        "DeleteNamespace": {"method": "DELETE", "requestUri": "/iceberg/v1/{prefix}/namespaces/{namespace}",
                            "located": namespace},
    }
    assert model["documented"]["page"] == S3TABLES_PAGE
    assert model["documented"]["definitions"] == [S3TABLES_RAW]
    assert model["documented"]["reference"] == S3TABLES_REFERENCE
    assert model["documented"]["members"] == "s3tables-iceberg-rest-members.json"
    assert model["documented"]["translations"] == "s3tables-iceberg-rest-translations.json"


@pytest.mark.parametrize("types", [
    # The reference lists the action with no resource type, or not at all.
    reference(PutTableData=[], GetTableData=["Table"]),
    reference(GetTableData=["Table"]),
])
def test_a_companion_the_service_reference_gives_no_resource_type_is_refused(s3tables, types):
    with pytest.raises(SystemExit, match="gives s3tables:PutTableData no resource type"):
        build_s3tables(s3tables, types=types)


def test_a_listed_route_locates_no_member_its_operations_request_lacks(s3tables):
    # RenameTable's request names the table by its namespace and name, which its route's path does not hold, so the
    # route locates its bucket alone; for a request without even that member it locates none.
    rename = ("renameTable", "POST /v1/{prefix}/tables/rename", "s3tables:RenameTable", "s3tables:RenameTable")
    model = build_s3tables(s3tables, listed(rename))
    assert model["operations"]["RenameTable"] == {"method": "POST", "requestUri": "/iceberg/v1/{prefix}/tables/rename",
                                                  "located": {"tableBucketARN": "{prefix}"}}
    without = dict(INPUTS, RenameTable={"newName"})
    model = build_s3tables(s3tables, listed(rename), members=lambda scope, operation: without.get(operation, set()))
    assert model["operations"]["RenameTable"]["located"] == {}


def test_a_query_parameter_locates_a_member_on_its_own_route_alone():
    defined = r.defined_routes(S3TABLES_DEFINITION)
    carried, queried, bodied = r.evidence_members(EVIDENCE, defined, S3TABLES_DEFINITION.split("\n"), "evidence")
    assert carried == {"prefix": "tableBucketARN", "namespace": "namespace", "table": "name"}
    assert queried == {("GET", "/v1/config", "warehouse"): "tableBucketARN"}
    assert bodied == {}
    assert r.located_members(("GET", "/v1/{prefix}/namespaces"), defined[("GET", "/v1/{prefix}/namespaces")],
                             carried, {("GET", "/v1/{prefix}/namespaces", "warehouse"): "tableBucketARN"},
                             {"tableBucketARN"}) == {"tableBucketARN": "{prefix}"}


def test_a_listed_operation_of_one_action_on_two_routes_has_the_second_as_its_alternative(s3tables):
    page = listed(
        ("loadNamespaceMetadata", "GET /v1/{prefix}/namespaces/{namespace}", "s3tables:GetNamespace",
         "s3tables:GetNamespace"),
        ("dropNamespace", "DELETE /v1/{prefix}/namespaces/{namespace}", "s3tables:GetNamespace",
         "s3tables:GetNamespace"),
    )
    model = build_s3tables(s3tables, page)
    assert model["operations"]["GetNamespace"]["alternatives"] == [
        {"method": "DELETE", "requestUri": "/iceberg/v1/{prefix}/namespaces/{namespace}",
         "located": {"namespace": "{namespace}", "tableBucketARN": "{prefix}"}}]


def test_a_value_a_check_sends_in_a_body_gives_each_position_of_its_schema_on_every_route(s3tables):
    page = listed(
        ("createNamespace", "POST /v1/{prefix}/namespaces", "s3tables:CreateNamespace", "s3tables:CreateNamespace"),
        ("createTable", "POST /v1/{prefix}/namespaces/{namespace}/tables", "s3tables:CreateTable",
         "s3tables:CreateTable"),
        ("updateTable", "POST /v1/{prefix}/namespaces/{namespace}/tables/{table}",
         "s3tables:UpdateTableMetadataLocation", "s3tables:UpdateTableMetadataLocation"),
        ("renameTable", "POST /v1/{prefix}/tables/rename", "s3tables:RenameTable", "s3tables:RenameTable"),
    )
    model = build_s3tables(s3tables, page, dict(EVIDENCE, requests=[*EVIDENCE["requests"], COMMIT]))
    operations = model["operations"]
    # The commit's TableIdentifier gives its namespace and name wherever a body holds one, and its Namespace wherever
    # a body holds one: a rename's at both its source and its destination. A value passed as no member says nothing.
    assert operations["UpdateTableMetadataLocation"]["inBody"] == {"name": ["identifier.name"],
                                                                   "namespace": ["identifier.namespace"]}
    assert operations["RenameTable"]["inBody"] == {"name": ["destination.name", "source.name"],
                                                   "namespace": ["destination.namespace", "source.namespace"]}
    assert operations["CreateNamespace"]["inBody"] == {"namespace": ["namespace"]}
    # A create's name is a property of its own request, not a TableIdentifier's.
    assert "inBody" not in operations["CreateTable"]


def given(member: str) -> dict:
    return {"member": member, "sent": ["catalog.renameTable(request.source(), request.destination());"]}


# The translation of a rename into S3 Tables', as Apache Iceberg's handlers and AWS's catalog give it.
RENAME = {"operation": "renameTable", "request": "RenameTableRequest", "s3tables": "RenameTable",
          "handler": "public static void renameTable(Catalog catalog, RenameTableRequest request) {",
          "catalog": "public void renameTable(TableIdentifier from, TableIdentifier to) {",
          "body": {"source.name": given("name"), "source.namespace": given("namespace"),
                   "destination.name": given("newName"), "destination.namespace": given("newNamespaceName")}}
RENAME_ROW = ("renameTable", "POST /v1/{prefix}/tables/rename", "s3tables:RenameTable", "s3tables:RenameTable")


def test_a_translated_body_locates_each_member_at_its_position(s3tables):
    model = build_s3tables(s3tables, listed(RENAME_ROW), dict(EVIDENCE, requests=[*EVIDENCE["requests"], COMMIT]),
                           translations=[RENAME])
    # The rename's source is the table renamed, its destination the new name: each part where the translation puts it,
    # beside the bucket its path holds. The commit's TableIdentifier gives the body no other member at those positions.
    assert model["operations"]["RenameTable"] == {
        "method": "POST", "requestUri": "/iceberg/v1/{prefix}/tables/rename",
        "located": {"name": "body.source.name", "namespace": "body.source.namespace",
                    "newName": "body.destination.name", "newNamespaceName": "body.destination.namespace",
                    "tableBucketARN": "{prefix}"}}


@pytest.mark.parametrize("translation, refusal", [
    (dict(RENAME, s3tables="UpdateTable"), "builds UpdateTable, not RenameTable"),
    (dict(RENAME, request="CommitTableRequest"), "a body of RenameTableRequest"),
    (dict(RENAME, body={"source.table": given("name")}), "does not define"),
    (dict(RENAME, body={"source.name": given("tableName")}), "botocore's RenameTable does not take"),
    (dict(RENAME, body={"source.name": given("tableBucketARN")}), "carries tableBucketARN in {prefix}"),
    (dict(RENAME, operation="dropTable"), "lists no route of"),
])
def test_a_translation_the_route_specification_or_botocore_do_not_bear_out_is_refused(s3tables, translation,
                                                                                        refusal):
    with pytest.raises(SystemExit, match=refusal):
        build_s3tables(s3tables, listed(RENAME_ROW), translations=[translation])


@pytest.mark.parametrize("request_, refusal", [
    (dict(COMMIT, body={"identifier.table": passed("name")}), "does not define"),
    (dict(COMMIT, body={"identifier.name.first": passed("name")}), "does not define"),
    (dict(COMMIT, method="GET"), "takes none"),
    (dict(COMMIT, body={"identifier.namespace": passed("namespace", "name")}), "not one member"),
])
def test_a_body_value_the_specification_does_not_bear_out_is_refused(s3tables, request_, refusal):
    with pytest.raises(SystemExit, match=refusal):
        build_s3tables(s3tables, evidence=dict(EVIDENCE, requests=[*EVIDENCE["requests"], request_]))


@pytest.mark.parametrize("row, refusal", [
    (("listNamespaces", "GET /v1/{prefix}/namespaces", "s3tables:ListNamespaces", "s3tables:GetNamespace"),
     "is not its first CloudTrail event"),
    (("renameTable", "POST /v1/{prefix}/tables/move", "s3tables:RenameTable", "s3tables:RenameTable"),
     "is no route"),
    (("listNamespaces", "PUT /v1/{prefix}/namespaces", "s3tables:ListNamespaces", "s3tables:ListNamespaces"),
     "is no route"),
])
def test_a_listed_row_whose_actions_or_route_the_page_and_definition_do_not_bear_out_is_refused(s3tables, row,
                                                                                               refusal):
    with pytest.raises(SystemExit, match=refusal):
        build_s3tables(s3tables, listed(row))


def test_a_listed_endpoint_whose_rows_give_actions_of_two_namespaces_is_refused(s3tables):
    page = listed(
        ("listNamespaces", "GET /v1/{prefix}/namespaces", "s3tables:ListNamespaces", "s3tables:ListNamespaces"),
        ("loadNamespaceMetadata", "GET /v1/{prefix}/namespaces/{namespace}", "glue:GetDatabase", "glue:GetDatabase"),
    )
    with pytest.raises(SystemExit, match="more than one namespace"):
        build_s3tables(s3tables, page)


def test_a_page_with_no_table_under_the_headings_is_refused(s3tables):
    with pytest.raises(SystemExit, match="lists no operation"):
        build_s3tables(s3tables, page())


def test_a_page_giving_no_one_endpoint_format_or_specification_is_refused(s3tables):
    unformatted = LISTED.replace("have the following format:", "are regional.")
    with pytest.raises(SystemExit, match="no one format"):
        build_s3tables(s3tables, unformatted)
    unlinked = LISTED.replace("Open API specification", "specification")
    with pytest.raises(SystemExit, match="no one Open API specification"):
        build_s3tables(s3tables, unlinked)


def test_evidence_sent_under_another_root_than_the_page_gives_is_refused(s3tables):
    with pytest.raises(SystemExit, match="send under /catalog"):
        build_s3tables(s3tables, evidence=dict(EVIDENCE, root="/catalog"))


@pytest.mark.parametrize("request_, refusal", [
    # One parameter of the specification sent as two members.
    (sent("GET", "/v1/{prefix}/namespaces", {"prefix": passed("tableBucketARN", "namespace")}), "not one member"),
    # A request no route of the specification takes.
    (sent("GET", "/v1/{prefix}/catalogs", {"prefix": passed("tableBucketARN")}), "takes 0 routes"),
    # A query parameter its route does not declare.
    (sent("GET", "/v1/{prefix}/namespaces", query={"warehouse": passed("tableBucketARN")}),
     "declares no such query parameter"),
])
def test_evidence_the_specification_does_not_bear_out_is_refused(s3tables, request_, refusal):
    with pytest.raises(SystemExit, match=refusal):
        build_s3tables(s3tables, evidence=dict(EVIDENCE, requests=[*EVIDENCE["requests"], request_]))


def test_verify_compares_a_listed_endpoint_with_its_page(monkeypatch, s3tables):
    monkeypatch.setattr(r, "DOCUMENTED", {"s3tables-iceberg-rest": s3tables})
    refusal = {"status": 403, "response": "ForbiddenResponse", "errorWrapperMember": "error"}
    sources = {S3TABLES_PAGE: LISTED, S3TABLES_RAW: S3TABLES_DEFINITION, S3TABLES_REFERENCE: REFERENCE}
    vendored = r.carried_documented(r.render(r.build({}, "test", {
        "s3tables-iceberg-rest": r.build_documented(s3tables, fetcher(sources), inputs)})))
    assert vendored["s3tables-iceberg-rest"]["documented"]["accessDenied"] == refusal
    assert r.verify_documented(vendored, fetcher(sources), inputs) == 0
    moved = LISTED.replace("s3tables:GetTableData", "s3tables:PutTableData")
    assert r.verify_documented(vendored, fetcher(dict(sources, **{S3TABLES_PAGE: moved})), inputs) == 1
    retyped = reference(PutTableData=["TableBucket"], GetTableData=["Table"])
    assert r.verify_documented(vendored, fetcher(dict(sources, **{S3TABLES_REFERENCE: retyped})), inputs) == 1
    missing_403 = S3TABLES_DEFINITION.replace("\n".join(FORBIDDEN) + "\n", "", 1)
    with pytest.raises(SystemExit, match="GET /v1/config .*answers no 403"):
        r.build_documented(s3tables, fetcher({**sources, S3TABLES_RAW: missing_403}), inputs)


def test_a_definition_gives_each_route_its_query_parameters_and_its_labels_parameters():
    defined = r.defined_routes(S3TABLES_DEFINITION)
    assert defined[("GET", "/v1/config")] == {"query": {"warehouse"}, "labels": {}}
    assert defined[("GET", "/v1/{prefix}/namespaces")] == {"query": set(), "labels": {"prefix": "prefix"}}
    assert defined[("HEAD", "/v1/{prefix}/namespaces/{namespace}/tables/{table}")]["labels"] == {
        "prefix": "prefix", "namespace": "namespace", "table": "table"}
    # An entry naming a parameter the path holds no label of gives none.
    stray = S3TABLES_DEFINITION.replace("  /v1/{prefix}/tables/rename:\n" + "\n".join(shared("prefix")),
                                        "  /v1/{prefix}/tables/rename:\n" + "\n".join(shared("prefix", "table")))
    assert r.defined_routes(stray)[("POST", "/v1/{prefix}/tables/rename")]["labels"] == {"prefix": "prefix"}


def test_a_listed_row_spanning_cells_is_refused(s3tables):
    spanning = LISTED.replace("<td><p><code class=\"code\">getConfig</code></p></td>", "", 1)
    with pytest.raises(SystemExit, match="has 3 cells"):
        build_s3tables(s3tables, spanning)
