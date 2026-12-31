#!/usr/bin/env python3
"""Tests for fetch_s3tables_iceberg_rest_members.py, on a check in the layout of AWS's evaluation suite's checks of
S3 Tables' Iceberg REST endpoint."""

from __future__ import annotations

import json

import pytest

import fetch_s3tables_iceberg_rest_members as f
import vendored_sources

# A check laid out as the suite's are: a teardown helper, the signing helper sending under the endpoint's root, and a
# run sending Iceberg REST requests and S3 Tables requests with the same variables.
CHECK = '''
GROUP = "s3tables-iceberg-rest"


def _teardown(ctx, arn):
    def _cleanup():
        s3t = ctx.client("s3tables")
        namespace = "teardown-only"
        s3t.delete_namespace(tableBucketARN=arn, namespace=namespace)
        s3t.delete_table_bucket(tableBucketARN=arn)
    return _cleanup


def _rest(ctx, method, path, *, body=None, query=""):
    client = ctx.client("s3tables")
    base = client.meta.endpoint_url.rstrip("/") + "/iceberg"
    return base + path


def run(ctx):
    s3t = ctx.client("s3tables")
    arn = s3t.create_table_bucket(name="b")["arn"]
    ctx.on_cleanup(_teardown(ctx, arn))
    namespace = ctx.unique_name("ns")
    s3t.create_namespace(tableBucketARN=arn, namespace=[namespace])
    prefix = urllib.parse.quote(arn, safe="")
    _rest(ctx, "GET", "/v1/config", query="warehouse=" + urllib.parse.quote(arn, safe=""))
    _rest(ctx, "GET", f"/v1/{prefix}/namespaces/{namespace}")
    path = f"/v1/{prefix}/namespaces"
    _rest(ctx, "POST", path)
    table = "events"
    s3t.create_table(tableBucketARN=arn, namespace=namespace, name=table)

    def _commit(uuid):
        return _rest(ctx, "POST", f"/v1/{prefix}/namespaces/{namespace}/tables/{table}",
                     body={"identifier": {"namespace": [namespace], "name": table},
                           "requirements": [{"type": "assert-table-uuid", "uuid": uuid}], "mode": "strict"})

    _commit("u")
'''


def members(entry: dict) -> list[tuple[str, str]]:
    return [(passed["call"], passed["member"]) for passed in entry["passedAs"]]


def test_a_check_gives_each_request_it_sends_with_the_members_its_values_are_passed_as():
    requests = f.read_check("check.py", CHECK)

    assert [(request["method"], request["path"]) for request in requests] == [
        ("GET", "/v1/config"), ("GET", "/v1/{prefix}/namespaces/{namespace}"), ("POST", "/v1/{prefix}/namespaces"),
        ("POST", "/v1/{prefix}/namespaces/{namespace}/tables/{table}")]
    # The bucket's ARN, url-encoded into the query, is the one run passes to S3 Tables and to its teardown helper.
    warehouse = requests[0]["query"]["warehouse"]
    assert warehouse["value"] == 'urllib.parse.quote(arn, safe="")'
    assert members(warehouse) == [("create_namespace", "tableBucketARN"), ("create_table", "tableBucketARN"),
                                  ("delete_namespace", "tableBucketARN"), ("delete_table_bucket", "tableBucketARN")]
    # A path label holds the variable it encodes, through the variable bound to the encoding.
    labels = requests[1]["labels"]
    assert members(labels["prefix"]) == members(warehouse)
    # The helper's own `namespace` is not run's: only a helper's parameters are read as the variables passed in.
    assert members(labels["namespace"]) == [("create_namespace", "namespace"), ("create_table", "namespace")]
    # A path bound to a variable before it is sent.
    assert set(requests[2]["labels"]) == {"prefix"}
    assert requests[0]["check"] == f.RAW + "check.py"
    # A body's values by their path in it, a list of one variable as that variable: a function run defines sends it
    # too. A literal, or a value in a list of objects, is no variable's.
    assert requests[2]["body"] == {}
    committed = requests[3]["body"]
    assert set(committed) == {"identifier.namespace", "identifier.name"}
    assert committed["identifier.namespace"]["value"] == "[namespace]"
    assert members(committed["identifier.namespace"]) == [("create_namespace", "namespace"),
                                                          ("create_table", "namespace")]
    assert committed["identifier.name"]["value"] == '"events"'
    assert members(committed["identifier.name"]) == [("create_table", "name")]


def test_the_root_is_the_one_the_signing_helper_sends_under():
    assert f.root_of("check.py", CHECK) == "/iceberg"
    with pytest.raises(ValueError, match="sends to no root"):
        f.root_of("check.py", CHECK.replace('+ "/iceberg"', "+ suffix"))


@pytest.mark.parametrize("source, refusal", [
    (CHECK.replace('GROUP = "s3tables-iceberg-rest"', 'GROUP = "s3tables-control-plane"'), "not of"),
    (CHECK.replace('f"/v1/{prefix}/namespaces/{namespace}"', '"/v1/" + prefix'), "is no path"),
    (CHECK.replace('f"/v1/{prefix}/namespaces/{namespace}"', 'f"/v1/{prefix.upper()}"'), "other than a variable"),
    (CHECK.replace('query="warehouse=" +', 'query="warehouse" +'), "no query of one parameter"),
    (CHECK.replace("def _rest(", "def _send("), "has no run or no _rest"),
    (CHECK.replace("body={", "body=payload or {"), "no literal body"),
    (CHECK.replace('"mode": "strict"', '1: "strict"'), "a key other than a string"),
])
def test_a_check_laid_out_otherwise_is_refused(source, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.read_check("check.py", source)


def checks(source: str = CHECK, other: str | None = None):
    """The suite's checks, each `source`, and the last `other` where given."""
    def fetch(url: str) -> str:
        return other if other is not None and url == f.RAW + f.CHECKS[-1] else source
    return fetch


def test_checks_sending_under_more_than_one_root_are_refused():
    with pytest.raises(ValueError, match="more than one root"):
        f.build(checks(other=CHECK.replace('+ "/iceberg"', '+ "/catalog"')))


def test_the_vendored_file_is_stale_once_the_checks_say_something_else():
    vendored = json.loads(json.dumps(f.build(checks())))
    assert vendored["root"] == "/iceberg"
    assert len(vendored["requests"]) == 4 * len(f.CHECKS)
    assert not vendored_sources.stale(vendored, f.build(checks()), f.FIELDS)
    moved = CHECK.replace("s3t.create_namespace(tableBucketARN=arn,", "s3t.create_namespace(tableBucketArn=arn,")
    assert vendored_sources.stale(vendored, f.build(checks(moved)), f.FIELDS)
