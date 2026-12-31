"""Tests for served_namespaces: the scopes Floci's service catalog serves, and the namespaces AWS has."""
from __future__ import annotations

import json

import pytest

import served_namespaces as s

CATALOG = """
    private final ServiceCatalog catalog = new ServiceCatalog(List.of(
            descriptor("sqs", "sqs", true, true, "sqs", "memory", 5000L, AwsNamespaces.SQS, ServiceProtocol.QUERY,
                    protocols(ServiceProtocol.QUERY, ServiceProtocol.JSON),
                    Set.of("AmazonSQS."), Set.of("sqs"), Set.of("SQS"), Set.of()),
            descriptor("s3", "s3", true, true, "s3", "memory", 5000L, AwsNamespaces.S3, ServiceProtocol.REST_XML,
                    protocols(ServiceProtocol.REST_XML),
                    // s3express: directory-bucket clients sign with it
                    Set.of(), Set.of("s3", "s3express"), Set.of(), Set.of(S3Controller.class)),
            descriptor("cloudwatch", "cloudwatch", true, true, "cloudwatch", "memory", 5000L, null,
                    ServiceProtocol.QUERY, protocols(ServiceProtocol.QUERY),
                    Set.of("GraniteServiceVersion20100801."),
                    Set.of("monitoring"), Set.of(), Set.of())));

    private static ServiceDescriptor descriptor(String externalKey, Set<String> credentialScopes) {
        return null;
    }
"""


def test_each_descriptor_gives_the_credential_scopes_after_its_target_prefixes():
    assert s.credential_scopes(CATALOG) == [{"sqs"}, {"s3", "s3express"}, {"monitoring"}]


def test_an_rpc_v2_request_is_routed_by_the_set_after_the_scopes_and_by_the_target_prefixes():
    assert s.rpc_v2_services(CATALOG + '// "Unrouted"') == {"AmazonSQS", "SQS", "GraniteServiceVersion20100801"}


def test_a_descriptor_whose_scopes_are_not_string_literals_fails():
    with pytest.raises(ValueError, match="not string literals"):
        s.credential_scopes('descriptor("x", Set.of("X."), Set.of(SCOPE), Set.of())')
    with pytest.raises(ValueError, match="no credential scopes"):
        s.credential_scopes('descriptor("x", Set.of("X."))')
    with pytest.raises(ValueError, match="no descriptor"):
        s.credential_scopes("class Empty {}")


def test_the_catalog_floci_serves_from_is_read():
    scopes = set().union(*s.credential_scopes(s.CATALOG.read_text(encoding="utf-8")))
    assert {"sqs", "s3", "s3express", "monitoring", "dynamodb"} <= scopes
    assert "AWSEventsV2" in s.rpc_v2_services(s.CATALOG.read_text(encoding="utf-8"))


def test_the_reference_namespaces_are_every_one_of_the_vendored_index(tmp_path):
    index = tmp_path / "namespaces.json"
    index.write_text(json.dumps({"serviceNamespaces": ["a2c", "s3"]}))
    assert s.reference_namespaces(index) == ("a2c", "s3")
    assert {"a2c", "s3", "s3-object-lambda"} <= set(s.reference_namespaces())
