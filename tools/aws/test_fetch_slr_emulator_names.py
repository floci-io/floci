"""Tests for fetch_slr_emulator_names: every row of AWS's emulator's table of service-linked role names is read, on one
line or over several, and a table the script cannot read whole is refused."""
from __future__ import annotations

import pytest

import fetch_slr_emulator_names as fetcher

CATALOG = '''
/// The role name AWS PUBLISHES for a service principal's service-linked role.
pub const PUBLISHED_SERVICE_LINKED_ROLE_NAMES: &[(&str, &str)] = &[
    ("access-analyzer.amazonaws.com", "AWSServiceRoleForAccessAnalyzer"),
    // "Using service-linked roles for Amazon OpenSearch Service" names
    // AWSServiceRoleForAmazonElasticsearchService for the former.
    ("es.amazonaws.com", "AWSServiceRoleForAmazonElasticsearchService"),
    (
        "cassandra.application-autoscaling.amazonaws.com",
        "AWSServiceRoleForApplicationAutoScaling_CassandraTable",
    ),
];

pub const SERVICE_PRINCIPALS_TAKING_A_CUSTOM_SUFFIX: &[&str] = &["autoscaling.amazonaws.com"];
'''


def test_every_row_is_read_with_its_comments_left_out():
    assert fetcher.read_roles(CATALOG) == {
        "access-analyzer.amazonaws.com": "AWSServiceRoleForAccessAnalyzer",
        "cassandra.application-autoscaling.amazonaws.com": "AWSServiceRoleForApplicationAutoScaling_CassandraTable",
        "es.amazonaws.com": "AWSServiceRoleForAmazonElasticsearchService",
    }


def test_a_file_without_the_table_is_refused():
    with pytest.raises(ValueError, match="holds no PUBLISHED_SERVICE_LINKED_ROLE_NAMES table"):
        fetcher.read_roles(CATALOG.replace("PUBLISHED_SERVICE_LINKED_ROLE_NAMES", "ROLE_NAMES"))


def test_a_row_that_is_not_two_strings_is_refused():
    with pytest.raises(ValueError, match="not two strings"):
        fetcher.read_roles(CATALOG.replace('("es.amazonaws.com", ', '(ES_PRINCIPAL, '))


def test_a_principal_given_twice_is_refused():
    with pytest.raises(ValueError, match="gives es.amazonaws.com twice"):
        fetcher.read_roles(CATALOG.replace('"access-analyzer.amazonaws.com"', '"es.amazonaws.com"'))


def test_the_catalog_is_read_at_the_branchs_head_commit():
    commit = "a" * 40
    read = fetcher.sources(lambda url: '{"sha": "%s"}' % commit if url == fetcher.HEAD
                           else CATALOG if f"/{commit}/" in url else "")
    built = fetcher.build(read.__getitem__)
    assert built["_source"]["commit"] == commit
    assert built["roles"]["es.amazonaws.com"] == "AWSServiceRoleForAmazonElasticsearchService"
