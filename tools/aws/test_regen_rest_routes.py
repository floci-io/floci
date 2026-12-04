"""Tests for regen_rest_routes.

Run with: pytest tools/aws -q  (or: make aws-data-test)
"""
from __future__ import annotations

import gzip
import json

import pytest

import regen_rest_routes as r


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
    monkeypatch.setattr(r, "MODELS", ("apigatewayv2", "s3control", "efs"))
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
    monkeypatch.setattr(r, "MODELS", ("lambda",))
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
    monkeypatch.setattr(r, "LEGACY", {})
    for name in r.MODELS:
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


def test_a_non_denial_error_does_not_supply_the_denial_status():
    service = model("rest-json", "2020-01-01", GetThing=("GET", "/things/{Name}"))
    service["operations"]["GetThing"]["errors"] = [{"shape": "ValidationException"}]
    service["shapes"] = {"ValidationException": {"error": {"httpStatusCode": 400}}}
    doc = r.build({"quicksight": service}, "botocore test")
    assert "accessDeniedStatus" not in doc["models"]["quicksight"]


def test_models_sharing_a_scope_must_agree_on_the_denial_status():
    first = model("rest-json", "2020-01-01", GetThing=("GET", "/things/{Name}"))
    second = model("rest-json", "2020-01-01", GetThing=("GET", "/things/{Name}"))
    for service, status in ((first, 401), (second, 403)):
        service["operations"]["GetThing"]["errors"] = [{"shape": "AccessDeniedException"}]
        service["shapes"] = {"AccessDeniedException": {"error": {"httpStatusCode": status}}}
    with pytest.raises(SystemExit, match="conflicting access-denied HTTP statuses"):
        r.build({"lambda": first, "lambda-microvms": second}, "botocore test")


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


def fetcher(pages: dict[str, str]):
    def fetch(url: str) -> str:
        return pages[url]
    return fetch


def test_a_documented_endpoint_takes_each_rows_route_from_the_definition_it_links_under_the_pages_prefix():
    model = r.build_documented(GLUE, fetcher({PAGE: SERVED, RAW: "\n".join(DEFINITION_LINES)}))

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


def test_a_documented_endpoint_whose_operations_answer_a_403_otherwise_or_not_at_all_is_refused():
    definition = "\n".join(DEFINITION_LINES)
    # An operation the page serves that answers no 403 leaves a refusal of it unanswered.
    unanswered = definition.replace("      operationId: tableExists\n" + "\n".join(FORBIDDEN),
                                    "      operationId: tableExists")
    with pytest.raises(SystemExit, match="answers no 403"):
        r.build_documented(GLUE, fetcher({PAGE: SERVED, RAW: unanswered}))
    # Two responses for one refusal give it no one shape.
    other = definition.replace("      operationId: tableExists\n" + "\n".join(FORBIDDEN),
                               "      operationId: tableExists\n" + "\n".join(FORBIDDEN).replace(
                                   "ForbiddenResponse", "OtherForbiddenResponse")).replace(
        "  schemas:", "\n".join(COMPONENTS[2:8]).replace("ForbiddenResponse", "OtherForbiddenResponse")
        + "\n  schemas:")
    with pytest.raises(SystemExit, match="more than one response"):
        r.build_documented(GLUE, fetcher({PAGE: SERVED, RAW: other}))
    # A wrapper whose error lacks a member a refusal fills is not the specification's ErrorModel.
    untyped = definition.replace("        - type\n", "")
    with pytest.raises(SystemExit, match="does not wrap an error requiring message, type, code"):
        r.build_documented(GLUE, fetcher({PAGE: SERVED, RAW: untyped}))


def test_a_row_whose_iam_action_is_not_its_cloudtrail_event_is_refused():
    served = page(operation_table("ListNamespaces", ICEBERG, "GET/iceberg/v1/catalogs/{catalog}/namespaces",
                                  "glue:GetDatabases", "glue:GetDatabase", LINE["listNamespaces"]))
    with pytest.raises(SystemExit, match="is not its CloudTrail event"):
        r.build_documented(GLUE, fetcher({PAGE: served, RAW: "\n".join(DEFINITION_LINES)}))


def test_a_documented_endpoint_is_authorized_under_the_one_namespace_its_rows_iam_actions_share():
    # The page's rows give glue actions, so the endpoint is checked under glue.
    documented = r.build_documented(GLUE, fetcher({PAGE: SERVED, RAW: "\n".join(DEFINITION_LINES)}))
    assert documented["credentialScope"] == "glue"
    # Rows giving actions of two namespaces name no one scope, and are refused.
    served = page(operation_table("GetConfig", ICEBERG, "GET /iceberg/v1/config", "glue:GetCatalog",
                                  "glue:GetCatalog", LINE["getConfig"]),
                  operation_table("ListNamespaces", ICEBERG, "GET/iceberg/v1/catalogs/{catalog}/namespaces",
                                  "lakeformation:GetDatabase", "lakeformation:GetDatabase", LINE["listNamespaces"]))
    with pytest.raises(SystemExit, match="IAM actions of more than one namespace"):
        r.build_documented(GLUE, fetcher({PAGE: served, RAW: "\n".join(DEFINITION_LINES)}))


def test_a_link_that_anchors_no_method_or_a_page_with_no_row_of_the_type_is_refused():
    served = page(operation_table("ListNamespaces", ICEBERG, "GET/iceberg/v1/catalogs/{catalog}/namespaces",
                                  "glue:GetDatabase", "glue:GetDatabase", LINE["listNamespaces"] + 1))
    with pytest.raises(SystemExit, match="does not anchor an operation's method"):
        r.build_documented(GLUE, fetcher({PAGE: served, RAW: "\n".join(DEFINITION_LINES)}))
    with pytest.raises(SystemExit, match="documents no operation"):
        r.build_documented(GLUE, fetcher({PAGE: page(), RAW: ""}))


def test_check_carries_the_documented_routes_over_and_verify_compares_them_with_the_page(tmp_path, monkeypatch):
    monkeypatch.setattr(r, "DOCUMENTED", {"glue-iceberg-rest": GLUE})
    monkeypatch.setattr(r, "LEGACY", {})
    for name in r.MODELS:
        directory = tmp_path / "data" / name / "2020-01-01"
        directory.mkdir(parents=True)
        with gzip.open(directory / "service-2.json.gz", "wt", encoding="utf-8") as f:
            json.dump(model("rest-json", "2020-01-01", Ping=("GET", "/ping")), f)
    output = tmp_path / "rest-routes.json"
    data = ["--botocore-data", str(tmp_path / "data"), "--output", str(output)]
    documented = r.build_documented(GLUE, fetcher({PAGE: SERVED, RAW: "\n".join(DEFINITION_LINES)}))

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


def test_vendored_documented_routes_read_from_another_page_or_malformed_are_refused(monkeypatch):
    monkeypatch.setattr(r, "DOCUMENTED", {"glue-iceberg-rest": GLUE})
    documented = r.build_documented(GLUE, fetcher({PAGE: SERVED, RAW: "\n".join(DEFINITION_LINES)}))
    elsewhere = json.loads(json.dumps(documented))
    elsewhere["documented"]["page"] = "https://example.com/other.html"
    with pytest.raises(SystemExit, match="are not read from"):
        r.carried_documented(r.render(r.build({}, "test", {"glue-iceberg-rest": elsewhere})))
    malformed = json.loads(json.dumps(documented))
    malformed["operations"]["GetCatalog"] = {"method": "FETCH", "requestUri": "/iceberg/v1/config"}
    with pytest.raises(SystemExit, match="malformed"):
        r.carried_documented(r.render(r.build({}, "test", {"glue-iceberg-rest": malformed})))


S3TABLES_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-integrating-open-source.html"
S3TABLES = {
    "page": S3TABLES_PAGE,
    "columns": {"operation": "Iceberg REST operation", "path": "REST path", "actions": "S3 Tables IAM action",
                "events": "CloudTrail EventName"},
    "root": "/iceberg",
    "definition": RAW,
    "members": {"tableBucketARN": ["{prefix}", "?warehouse"], "namespace": ["{namespace}"], "name": ["{table}"]},
}


# The definition S3 Tables' rows are checked against: GetConfig declares its `warehouse` query parameter in place.
S3TABLES_DEFINITION = "\n".join(DEFINITION_LINES[:4] + [
    "      parameters:",
    "        - name: warehouse",
    "          in: query",
    "          required: false",
] + DEFINITION_LINES[4:])
RENAMING = S3TABLES_DEFINITION + "\n" + "\n".join([
    "  /v1/{prefix}/tables/rename:",
    "    post:",
    "      operationId: renameTable",
])


def listed(*rows: tuple[str, str, str, str]) -> str:
    """A page listing the operations in one table, its cells in code as the S3 User Guide sets them, with a brace
    in a span of its own."""
    heading = "".join(f"<th>{cell}</th>" for cell in S3TABLES["columns"].values())
    body = "".join("<tr>" + "".join(f'<td><p><code class="code">{cell.replace("{", "<span>{</span>")}</code></p></td>'
                                    for cell in row) + "</tr>" for row in rows)
    return f"<html><body><table><thead><tr>{heading}</tr></thead>{body}</table></body></html>"


LISTED = listed(
    ("getConfig", "GET /v1/config", "s3tables:GetTableBucket", "s3tables:GetTableBucket"),
    ("listNamespaces", "GET /v1/{prefix}/namespaces", "s3tables:ListNamespaces", "s3tables:ListNamespaces"),
    ("loadNamespaceMetadata", "GET /v1/{prefix}/namespaces/{namespace}", "s3tables:GetNamespace",
     "s3tables:GetNamespace"),
    ("createTable", "POST /v1/{prefix}/namespaces/{namespace}/tables", "s3tables:CreateTable, s3tables:PutTableData",
     "s3tables:CreateTable, s3tables:PutObject"),
    ("loadTable", "GET /v1/{prefix}/namespaces/{namespace}/tables/{table}",
     "s3tables:GetTableMetadataLocation, s3tables:GetTableData", "s3tables:GetTableMetadataLocation, s3tables:GetObject"),
    ("tableExists", "HEAD /v1/{prefix}/namespaces/{namespace}/tables/{table}", "s3tables:GetTable",
     "s3tables:GetTable"),
    ("dropNamespace", "DELETE /v1/{prefix}/namespaces/{namespace}", "s3tables:DeleteNamespace",
     "s3tables:DeleteNamespace"),
)


def test_a_page_listing_its_operations_in_one_table_gives_each_its_first_actions_route_and_members():
    model = r.build_documented(S3TABLES, fetcher({S3TABLES_PAGE: LISTED, RAW: S3TABLES_DEFINITION}))

    assert model["credentialScope"] == "s3tables"
    assert model["apiVersion"] == "apache-iceberg-1.6.1"
    namespace = {"namespace": "{namespace}", "tableBucketARN": "{prefix}"}
    table = {"name": "{table}", **namespace}
    assert model["operations"] == {
        # GetConfig names its bucket in its query, the others in their path.
        "GetTableBucket": {"method": "GET", "requestUri": "/iceberg/v1/config",
                           "located": {"tableBucketARN": "?warehouse"}},
        "ListNamespaces": {"method": "GET", "requestUri": "/iceberg/v1/{prefix}/namespaces",
                           "located": {"tableBucketARN": "{prefix}"}},
        "GetNamespace": {"method": "GET", "requestUri": "/iceberg/v1/{prefix}/namespaces/{namespace}",
                         "located": namespace},
        "CreateTable": {"method": "POST", "requestUri": "/iceberg/v1/{prefix}/namespaces/{namespace}/tables",
                        "located": namespace},
        "GetTableMetadataLocation": {"method": "GET",
                                     "requestUri": "/iceberg/v1/{prefix}/namespaces/{namespace}/tables/{table}",
                                     "located": table},
        "GetTable": {"method": "HEAD", "requestUri": "/iceberg/v1/{prefix}/namespaces/{namespace}/tables/{table}",
                     "located": table},
        "DeleteNamespace": {"method": "DELETE", "requestUri": "/iceberg/v1/{prefix}/namespaces/{namespace}",
                            "located": namespace},
    }
    assert model["documented"]["page"] == S3TABLES_PAGE
    assert model["documented"]["definitions"] == [RAW]
    assert model["documented"]["notChecked"] == ["createTable: s3tables:PutTableData",
                                                 "loadTable: s3tables:GetTableData"]


def test_a_listed_operation_of_one_action_on_two_routes_has_the_second_as_its_alternative():
    page = listed(
        ("loadNamespaceMetadata", "GET /v1/{prefix}/namespaces/{namespace}", "s3tables:GetNamespace",
         "s3tables:GetNamespace"),
        ("dropNamespace", "DELETE /v1/{prefix}/namespaces/{namespace}", "s3tables:GetNamespace",
         "s3tables:GetNamespace"),
    )
    model = r.build_documented(S3TABLES, fetcher({S3TABLES_PAGE: page, RAW: S3TABLES_DEFINITION}))
    assert model["operations"]["GetNamespace"]["alternatives"] == [
        {"method": "DELETE", "requestUri": "/iceberg/v1/{prefix}/namespaces/{namespace}",
         "located": {"namespace": "{namespace}", "tableBucketARN": "{prefix}"}}]


@pytest.mark.parametrize("row, refusal", [
    (("listNamespaces", "GET /v1/{prefix}/namespaces", "s3tables:ListNamespaces", "s3tables:GetNamespace"),
     "is not its first CloudTrail event"),
    (("renameTable", "POST /v1/{prefix}/tables/rename", "s3tables:RenameTable", "s3tables:RenameTable"),
     "is no route"),
    (("listNamespaces", "PUT /v1/{prefix}/namespaces", "s3tables:ListNamespaces", "s3tables:ListNamespaces"),
     "is no route"),
])
def test_a_listed_row_whose_actions_or_route_the_page_and_definition_do_not_bear_out_is_refused(row, refusal):
    with pytest.raises(SystemExit, match=refusal):
        r.build_documented(S3TABLES, fetcher({S3TABLES_PAGE: listed(row), RAW: S3TABLES_DEFINITION}))


def test_a_listed_endpoint_whose_rows_give_actions_of_two_namespaces_is_refused():
    page = listed(
        ("listNamespaces", "GET /v1/{prefix}/namespaces", "s3tables:ListNamespaces", "s3tables:ListNamespaces"),
        ("loadNamespaceMetadata", "GET /v1/{prefix}/namespaces/{namespace}", "glue:GetDatabase", "glue:GetDatabase"),
    )
    with pytest.raises(SystemExit, match="more than one namespace"):
        r.build_documented(S3TABLES, fetcher({S3TABLES_PAGE: page, RAW: S3TABLES_DEFINITION}))


def test_a_page_with_no_table_under_the_headings_is_refused():
    with pytest.raises(SystemExit, match="lists no operation"):
        r.build_documented(S3TABLES, fetcher({S3TABLES_PAGE: page(), RAW: S3TABLES_DEFINITION}))


def test_verify_compares_a_listed_endpoint_with_its_page(monkeypatch):
    monkeypatch.setattr(r, "DOCUMENTED", {"s3tables-iceberg-rest": S3TABLES})
    pages = fetcher({S3TABLES_PAGE: LISTED, RAW: S3TABLES_DEFINITION})
    vendored = r.carried_documented(r.render(r.build({}, "test",
                                                     {"s3tables-iceberg-rest": r.build_documented(S3TABLES, pages)})))
    assert r.verify_documented(vendored, pages) == 0
    moved = LISTED.replace("s3tables:GetTableData", "s3tables:GetTableObject")
    assert r.verify_documented(vendored, fetcher({S3TABLES_PAGE: moved, RAW: S3TABLES_DEFINITION})) == 1


def test_a_definition_gives_each_route_the_query_parameters_it_declares_in_place():
    defined = r.defined_routes(S3TABLES_DEFINITION)
    assert defined[("GET", "/v1/config")] == {"warehouse"}
    assert defined[("GET", "/v1/{prefix}/namespaces")] == set()
    assert ("HEAD", "/v1/{prefix}/namespaces/{namespace}/tables/{table}") in defined


def test_a_route_locates_a_member_in_a_query_parameter_only_where_its_definition_declares_it():
    members = S3TABLES["members"]
    assert r.route_members(members, "/v1/config", {"warehouse"}) == {"tableBucketARN": "?warehouse"}
    assert r.route_members(members, "/v1/config", set()) == {}
    assert r.route_members(members, "/v1/{prefix}/namespaces", {"warehouse"}) == {"tableBucketARN": "{prefix}"}


def test_a_listed_operation_is_checked_on_the_resource_the_endpoint_names_for_it():
    spec = dict(S3TABLES, resources={"RenameTable": "{prefix}/table/*"})
    rename = ("renameTable", "POST /v1/{prefix}/tables/rename", "s3tables:RenameTable", "s3tables:RenameTable")
    model = r.build_documented(spec, fetcher({S3TABLES_PAGE: listed(rename), RAW: RENAMING}))
    assert model["operations"]["RenameTable"] == {
        "method": "POST", "requestUri": "/iceberg/v1/{prefix}/tables/rename",
        "located": {"tableBucketARN": "{prefix}"}, "resource": "{prefix}/table/*"}


@pytest.mark.parametrize("resources", [
    {"RenameTable": "{namespace}/table/*"},
    {"RenameTable": "table/*"},
    {"DropTable": "{prefix}/table/*"},
])
def test_a_resource_naming_no_listed_operation_or_no_label_of_its_route_is_refused(resources):
    spec = dict(S3TABLES, resources=resources)
    rename = ("renameTable", "POST /v1/{prefix}/tables/rename", "s3tables:RenameTable", "s3tables:RenameTable")
    with pytest.raises(SystemExit, match="names a label of"):
        r.build_documented(spec, fetcher({S3TABLES_PAGE: listed(rename), RAW: RENAMING}))


def test_a_listed_row_spanning_cells_is_refused():
    spanning = LISTED.replace("<td><p><code class=\"code\">getConfig</code></p></td>", "", 1)
    with pytest.raises(SystemExit, match="has 3 cells"):
        r.build_documented(S3TABLES, fetcher({S3TABLES_PAGE: spanning, RAW: S3TABLES_DEFINITION}))


def test_vendored_routes_checked_against_another_definition_are_not_carried(monkeypatch):
    monkeypatch.setattr(r, "DOCUMENTED", {"s3tables-iceberg-rest": S3TABLES})
    pages = fetcher({S3TABLES_PAGE: LISTED, RAW: S3TABLES_DEFINITION})
    vendored = r.render(r.build({}, "test", {"s3tables-iceberg-rest": r.build_documented(S3TABLES, pages)}))
    newer = RAW.replace("apache-iceberg-1.6.1", "apache-iceberg-1.7.0")
    monkeypatch.setattr(r, "DOCUMENTED", {"s3tables-iceberg-rest": dict(S3TABLES, definition=newer)})
    with pytest.raises(SystemExit, match="not checked against"):
        r.carried_documented(vendored)
