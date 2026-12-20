#!/usr/bin/env python3
"""Tests for fetch_glue_iceberg_rest_translations.py, on sources in the layout of Apache Iceberg's REST catalog
reference server and handlers and its Glue catalog."""

from __future__ import annotations

import json

import pytest

import fetch_glue_iceberg_rest_translations as f
import vendored_sources
from test_fetch_s3tables_iceberg_rest_translations import HANDLERS

# Path readers laid out as the reference server's are.
ADAPTER = '''
public class RESTCatalogAdapter {
  private static Namespace namespaceFromPathVars(Map<String, String> pathVars) {
    return RESTUtil.decodeNamespaceAsPathSegment(
        pathVars.get("namespace"), NAMESPACE_SEPARATOR_URLENCODED_UTF_8);
  }

  private static TableIdentifier tableIdentFromPathVars(Map<String, String> pathVars) {
    return TableIdentifier.of(
        namespaceFromPathVars(pathVars), RESTUtil.decodePathSegment(pathVars.get("table")));
  }
}
'''

# A Glue catalog laid out as Apache Iceberg's is: members given a converter's result, a table identifier's name, a
# variable assigned a converter's result, and a structure a converter builds.
CATALOG = '''
public class GlueCatalog {
  @Override
  public boolean dropTable(TableIdentifier identifier, boolean purge) {
      glue.deleteTable(
          DeleteTableRequest.builder()
              .catalogId(awsProperties.glueCatalogId())
              .databaseName(
                  IcebergToGlueConverter.getDatabaseName(
                      identifier, awsProperties.glueCatalogSkipNameValidation()))
              .name(identifier.name())
              .build());
      return true;
  }

  @Override
  public void createNamespace(Namespace namespace, Map<String, String> metadata) {
      glue.createDatabase(
          CreateDatabaseRequest.builder()
              .catalogId(awsProperties.glueCatalogId())
              .databaseInput(
                  IcebergToGlueConverter.toDatabaseInput(
                      namespace, metadata, awsProperties.glueCatalogSkipNameValidation()))
              .build());
  }

  @Override
  public Map<String, String> loadNamespaceMetadata(Namespace namespace) {
    String databaseName =
        IcebergToGlueConverter.toDatabaseName(
            namespace, awsProperties.glueCatalogSkipNameValidation());
    Database database =
        glue.getDatabase(
                GetDatabaseRequest.builder()
                    .catalogId(awsProperties.glueCatalogId())
                    .name(databaseName)
                    .build())
            .database();
    return database.parameters();
  }
}
'''

# Table operations laid out as Apache Iceberg's are: fields the constructor assigns, given to each request, one in a
# nested builder past a lambda.
TABLE_OPERATIONS = '''
public class GlueTableOperations {
  GlueTableOperations(GlueClient glue, AwsProperties awsProperties, TableIdentifier tableIdentifier) {
    this.databaseName =
        IcebergToGlueConverter.getDatabaseName(
            tableIdentifier, awsProperties.glueCatalogSkipNameValidation());
    this.tableName =
        IcebergToGlueConverter.getTableName(
            tableIdentifier, awsProperties.glueCatalogSkipNameValidation());
  }

  private Table getGlueTable() {
      GetTableResponse response =
          glue.getTable(
              GetTableRequest.builder()
                  .catalogId(awsProperties.glueCatalogId())
                  .databaseName(databaseName)
                  .name(tableName)
                  .build());
      return response.table();
  }

  void persistGlueTable(Table glueTable, Map<String, String> parameters, TableMetadata metadata) {
      glue.updateTable(
          UpdateTableRequest.builder()
              .overrideConfiguration(c -> c.addMetricPublisher(retryDetector))
              .databaseName(databaseName)
              .tableInput(
                  TableInput.builder()
                      .applyMutation(
                          builder ->
                              IcebergToGlueConverter.setTableInputInformation(
                                  builder, metadata, glueTable))
                      .name(tableName)
                      .parameters(parameters)
                      .build())
              .build());
  }
}
'''

# A converter laid out as Apache Iceberg's is.
CONVERTER = '''
class IcebergToGlueConverter {
  static boolean isValidNamespace(Namespace namespace) {
    if (namespace.levels().length != 1) {
      return false;
    }
    return true;
  }

  static String toDatabaseName(Namespace namespace, boolean skipNameValidation) {
    if (!skipNameValidation) {
      validateNamespace(namespace);
    }

    return namespace.level(0);
  }

  static String getDatabaseName(TableIdentifier tableIdentifier, boolean skipNameValidation) {
    return toDatabaseName(tableIdentifier.namespace(), skipNameValidation);
  }

  static DatabaseInput toDatabaseInput(
      Namespace namespace, Map<String, String> metadata, boolean skipNameValidation) {
    DatabaseInput.Builder builder =
        DatabaseInput.builder().name(toDatabaseName(namespace, skipNameValidation));
    return builder.build();
  }

  static String getTableName(TableIdentifier tableIdentifier, boolean skipNameValidation) {
    return tableIdentifier.name();
  }
}
'''


def sources(adapter: str = ADAPTER, handlers: str = HANDLERS, catalog: str = CATALOG,
            table_operations: str = TABLE_OPERATIONS, converter: str = CONVERTER):
    return {f.ADAPTER: adapter, f.HANDLERS: handlers, f.CATALOG: catalog, f.TABLE_OPERATIONS: table_operations,
            f.CONVERTER: converter}.__getitem__


def parts(built: dict) -> dict:
    return {request: {member: given["part"] for member, given in members.items()}
            for request, members in built["requests"].items()}


def test_each_part_is_read_where_a_request_names_it_and_the_member_the_glue_catalog_gives_it():
    built = f.build(sources())

    assert {label: given["part"] for label, given in built["labels"].items()} == {
        "namespace": "namespace", "table": "name"}
    assert {kind: {name: given["part"] for name, given in properties.items()}
            for kind, properties in built["bodies"].items()} == {
        "CreateNamespaceRequest": {"namespace": "namespace"}, "CreateTableRequest": {"name": "name"}}
    assert parts(built) == {
        "CreateDatabase": {"databaseInput.name": "namespace"},
        "DeleteTable": {"databaseName": "namespace", "name": "name"},
        "GetDatabase": {"name": "namespace"},
        "GetTable": {"databaseName": "namespace", "name": "name"},
        "UpdateTable": {"databaseName": "namespace", "tableInput.name": "name"},
    }
    # Each line read, as it stands: the builder's call, the variable's assignment and the converter's lines, its
    # requirement of one level among them.
    assert built["requests"]["GetDatabase"]["name"]["sent"] == [
        ".name(databaseName)",
        "String databaseName = IcebergToGlueConverter.toDatabaseName( namespace, "
        "awsProperties.glueCatalogSkipNameValidation());",
        "if (namespace.levels().length != 1) {",
        "return namespace.level(0);",
        "static String toDatabaseName(Namespace namespace, boolean skipNameValidation) {"]
    assert built["labels"]["table"]["sent"] == [
        "private static TableIdentifier tableIdentFromPathVars(Map<String, String> pathVars) {",
        'namespaceFromPathVars(pathVars), RESTUtil.decodePathSegment(pathVars.get("table")));']
    assert built["bodies"]["CreateTableRequest"]["name"]["sent"] == [
        "TableIdentifier ident = TableIdentifier.of(namespace, request.name());"]


def test_a_member_given_two_parts_or_a_name_of_no_table_identifier_is_left_out():
    two_parts = CATALOG.replace("    return database.parameters();", "    String databaseName = identifier.name();")
    assert "GetDatabase" not in parts(f.build(sources(catalog=two_parts)))
    builds = CATALOG.replace("public class GlueCatalog {", """public class GlueCatalog {
  public void probe(TableIdentifier identifier) {
      glue.getTable(GetTableRequest.builder().name(IcebergToGlueConverter.getDatabaseName(identifier, false)).build());
  }
""")
    assert parts(f.build(sources(catalog=builds)))["GetTable"] == {"databaseName": "namespace"}
    other = CATALOG.replace(".name(identifier.name())", ".name(database.name())")
    assert parts(f.build(sources(catalog=other)))["DeleteTable"] == {"databaseName": "namespace"}


@pytest.mark.parametrize("changed, refusal", [
    ({"converter": CONVERTER.replace("if (namespace.levels().length != 1) {", "if (namespace.isEmpty()) {")},
     "nothing requires one"),
    ({"adapter": ADAPTER.replace('pathVars.get("namespace"), NAMESPACE', 'pathVars.get("ns") + pathVars.get("n")')},
     "takes 2 labels"),
    ({"adapter": ADAPTER.replace("private static TableIdentifier", "private static String")},
     "reads no namespace and table name"),
    ({"handlers": HANDLERS.replace("request.namespace()", "namespaceOf(request)")
      .replace("request.name()", "nameOf(request)")}, "no handler reads"),
    ({"catalog": "class GlueCatalog {}", "table_operations": "class GlueTableOperations {}"},
     "builds no request naming"),
    ({"converter": CONVERTER + CONVERTER}, "declares 2 methods"),
])
def test_sources_laid_out_otherwise_are_refused(changed, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(sources(**changed))


def test_the_vendored_file_is_stale_once_the_sources_say_something_else():
    vendored = json.loads(json.dumps(f.build(sources())))
    assert not vendored_sources.stale(vendored, f.build(sources()), f.FIELDS)
    moved = sources(catalog=CATALOG.replace(".name(databaseName)", ".locationUri(databaseName)"))
    assert vendored_sources.stale(vendored, f.build(moved), f.FIELDS)
