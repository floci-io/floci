#!/usr/bin/env python3
"""Tests for fetch_s3tables_iceberg_rest_translations.py, on sources in the layout of Apache Iceberg's REST catalog
handlers and AWS's S3 Tables Catalog for Apache Iceberg."""

from __future__ import annotations

import json

import pytest

import fetch_s3tables_iceberg_rest_translations as f
import vendored_sources

# Handlers laid out as Apache Iceberg's are, which the Glue translations' tests read too: a rename passing its
# request's properties to the catalog's call, creates reading a namespace or a table's name from their body, and a
# drop reading neither.
HANDLERS = '''
public class CatalogHandlers {
  public static CreateNamespaceResponse createNamespace(
      SupportsNamespaces catalog, CreateNamespaceRequest request) {
    Namespace namespace = request.namespace();
    catalog.createNamespace(namespace, request.properties());
    return null;
  }

  public static LoadTableResponse createTable(
      Catalog catalog, Namespace namespace, CreateTableRequest request) {
    request.validate();
    TableIdentifier ident = TableIdentifier.of(namespace, request.name());
    return null;
  }

  public static void dropTable(Catalog catalog, TableIdentifier ident) {
    catalog.dropTable(ident, false);
  }

  public static void renameTable(Catalog catalog, RenameTableRequest request) {
    catalog.renameTable(request.source(), request.destination());
  }
}
'''

# A catalog laid out as AWS's is: the call's arguments' parts given to the S3 Tables request it builds, directly and
# through variables, one assigned on two branches, one assigned null first.
CATALOG = '''
public class S3TablesCatalog {
    @Override
    public void renameTable(TableIdentifier from, TableIdentifier to) {
        validateSingleLevelNamespace(to.namespace(), 2);
        String sourceNamespaceName = from.namespace().toString();
        String targetNamespaceName = null;
        int sourceNamespaceLevel = from.namespace().levels().length;
        if (to.namespace().levels().length > sourceNamespaceLevel) {
            targetNamespaceName = to.namespace().level(sourceNamespaceLevel);
        } else {
            targetNamespaceName = to.namespace().toString();
        }
        try {
            tablesClient.renameTable(
                RenameTableRequest.builder()
                    .name(from.name())
                    .newName(to.name())
                    .namespace(sourceNamespaceName)
                    .newNamespaceName(targetNamespaceName)
                    .tableBucketARN(catalogOptions.get(CatalogProperties.WAREHOUSE_LOCATION))
                    .build());
        } catch (AccessDeniedException e) {
            throw e;
        }
    }
}
'''


def sources(handlers: str = HANDLERS, catalog: str = CATALOG):
    return {f.HANDLERS: handlers, f.CATALOG: catalog}.__getitem__


def test_each_body_position_is_the_member_its_argument_part_is_given_as():
    translation, = f.build(sources())["translations"]

    assert translation["operation"] == "renameTable"
    assert translation["request"] == "RenameTableRequest"
    assert translation["s3tables"] == "RenameTable"
    assert {position: given["member"] for position, given in translation["body"].items()} == {
        "source.name": "name", "source.namespace": "namespace",
        "destination.name": "newName", "destination.namespace": "newNamespaceName"}
    # Each line read, as it stands: the handler's call, each assignment of a variable, and the builder's call. The
    # table bucket comes from no argument, and the null a variable starts as is no assignment of a part.
    assert translation["body"]["destination.namespace"]["sent"] == [
        "catalog.renameTable(request.source(), request.destination());",
        "targetNamespaceName = to.namespace().level(sourceNamespaceLevel);",
        "targetNamespaceName = to.namespace().toString();",
        ".newNamespaceName(targetNamespaceName)"]
    assert translation["handler"] == "public static void renameTable(Catalog catalog, RenameTableRequest request) {"
    assert translation["catalog"] == "public void renameTable(TableIdentifier from, TableIdentifier to) {"


def test_a_variable_assigned_two_parts_gives_its_member_none():
    catalog = CATALOG.replace("targetNamespaceName = to.namespace().toString();",
                              "targetNamespaceName = to.name().toString();")
    translation, = f.build(sources(catalog=catalog))["translations"]
    assert "destination.namespace" not in translation["body"]
    assert "destination.name" in translation["body"]


@pytest.mark.parametrize("handlers, catalog, refusal", [
    (HANDLERS.replace("renameTable(Catalog", "renameTables(Catalog"), CATALOG, "declares 0 methods"),
    (HANDLERS.replace("catalog.renameTable(", "catalog.rename("), CATALOG, "makes no renameTable call"),
    (HANDLERS.replace("request.destination()", "destination"), CATALOG, "no property of its request"),
    (HANDLERS, CATALOG.replace("RenameTableRequest.builder()", "request()"), "builds no request"),
    (HANDLERS, CATALOG.replace(".name(from.name())", ".name(other.name())"), "none of its arguments"),
    (HANDLERS, CATALOG + CATALOG, "declares 2 methods"),
])
def test_sources_laid_out_otherwise_are_refused(handlers, catalog, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(sources(handlers, catalog))


def test_the_vendored_file_is_stale_once_the_sources_say_something_else():
    vendored = json.loads(json.dumps(f.build(sources())))
    assert not vendored_sources.stale(vendored, f.build(sources()), f.FIELDS)
    renamed = sources(catalog=CATALOG.replace(".newName(to.name())", ".newName(from.name())"))
    assert vendored_sources.stale(vendored, f.build(renamed), f.FIELDS)
