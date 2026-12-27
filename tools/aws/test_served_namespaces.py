"""Tests for served_namespaces: the IAM namespaces Floci serves, read from its service catalog."""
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


def written(tmp_path, signed: dict[str, dict]) -> tuple:
    """The catalog, a vendored table authorizing `monitoring` under `cloudwatch`, and routes whose models sign the
    operations `signed` gives elsewhere."""
    catalog = tmp_path / "ResolvedServiceCatalog.java"
    catalog.write_text(CATALOG, encoding="utf-8")
    authorized = tmp_path / "iam-authorized-actions.json"
    authorized.write_text(json.dumps({"scopeNamespaces": {"monitoring": "cloudwatch"}}), encoding="utf-8")
    routes = tmp_path / "rest-routes.json"
    routes.write_text(json.dumps({"models": {client: {"credentialScope": scope, "signedElsewhere": elsewhere}
                                             for client, (scope, elsewhere) in signed.items()}}), encoding="utf-8")
    return catalog, authorized, routes


def test_a_scope_is_read_as_the_namespace_the_vendored_table_authorizes_it_under(tmp_path):
    assert s.served_namespaces(*written(tmp_path, {})) == ("cloudwatch", "s3", "s3express", "sqs")


def test_a_name_a_served_client_signs_an_operation_for_is_read_and_an_unserved_clients_is_not(tmp_path):
    signed = {"s3": ("s3", {"WriteGetObjectResponse": "s3-object-lambda"}),
              "other": ("other", {"Elsewhere": "unserved-elsewhere"})}
    assert s.served_namespaces(*written(tmp_path, signed)) == ("cloudwatch", "s3", "s3-object-lambda", "s3express",
                                                               "sqs")


def test_a_descriptor_whose_scopes_are_not_string_literals_fails():
    with pytest.raises(ValueError, match="not string literals"):
        s.credential_scopes('descriptor("x", Set.of("X."), Set.of(SCOPE), Set.of())')
    with pytest.raises(ValueError, match="no credential scopes"):
        s.credential_scopes('descriptor("x", Set.of("X."))')
    with pytest.raises(ValueError, match="no descriptor"):
        s.credential_scopes("class Empty {}")


def test_the_catalog_floci_serves_from_is_read():
    served = s.served_namespaces()
    assert {"sqs", "s3", "s3express", "s3-object-lambda", "cloudwatch", "iot", "dynamodb"} <= set(served)
    assert "monitoring" not in served


def test_the_reference_namespaces_are_every_one_of_the_vendored_index_and_hold_those_served(tmp_path):
    index = tmp_path / "namespaces.json"
    index.write_text(json.dumps({"serviceNamespaces": ["a2c", "s3"]}))
    assert s.reference_namespaces(index) == ("a2c", "s3")
    assert set(s.served_namespaces()) < set(s.reference_namespaces())
