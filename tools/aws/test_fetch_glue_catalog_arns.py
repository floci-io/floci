#!/usr/bin/env python3
"""Tests for fetch_glue_catalog_arns.py, on pages in the AWS Glue Developer Guide's and the Aurora User Guide's
markup."""
from __future__ import annotations

import json

import pytest

import fetch_glue_catalog_arns as f

R = '<code class="replaceable">{}</code>'
HEAD = f'arn:aws:glue:{R.format("region")}:{R.format("account-id")}:'
CATALOG = ("Catalog", f'<p><code class="code">{HEAD}catalog</code></p>'
           '<p>For example: <code class="code">arn:aws:glue:us-east-1:123456789012:catalog</code></p>')
DATABASE = ("Database", f'<p><code class="code">{HEAD}database/{R.format("database name")}</code></p>'
            '<p>For example: <code class="code">arn:aws:glue:us-east-1:123456789012:database/db1</code></p>')
FEDERATED_TABLE = ("Federated S3 table", f'<p> <code class="code">{HEAD}table/s3tablescatalog/'
                   f'{R.format("child catalog name")}/{R.format("database name")}/{R.format("table name")}</code> '
                   '</p> <p>For example: <code class="code">arn:aws:glue:us-east-1:123456789012:table/s3tablescatalog/'
                   'amzn-s3-demo-bucket1/nsdb1/s3tbl1</code></p>')
# A row whose ARN ends past its code element and whose example is partly outside one, as the link container's are.
LINK = ("Catalog link container", f'<p><code class="code">{HEAD}catalog</code>/{R.format("link container name")}</p>'
        '<p>For example:\n <code class="code">arn:aws:glue:glue:us-east-1:123456789012:catalog</code>/link-example</p>')
# A row with a note after its example, as the top-level catalog's is.
TOP = ("Federated or managed catalog", f'<p>\n <code class="code">{HEAD}catalog/{R.format("top-level catalog name")}'
       '</code>\n</p><p>For example: <code class="code">arn:aws:glue:us-east-1:123456789012:catalog/nscatalog'
       '</code></p>'
       '<p>ARN format for a managed catalog follows the same structure.</p>')
FUNCTION = ("User-defined function", f'<p><code class="code">{HEAD}userDefinedFunction/{R.format("database name")}/'
            f'{R.format("user-defined function name")}</code></p><p>For example: <code class="code">'
            'arn:aws:glue:us-east-1:123456789012:userDefinedFunction/db1/func1</code></p>')


def arn_page(*rows: tuple[str, str], other_table: bool = True) -> str:
    table = ('<table id="d0e1"><thead><tr><th><b>Resource type</b></th><th><b>ARN format</b></th></tr></thead>'
             + "".join(f'<tr><td tabindex="-1"><p>{kind}</p></td><td tabindex="-1">{arn}</td></tr>'
                       for kind, arn in rows) + "</table>")
    other = ('<table id="d0e2"><tr><th><b>Resource type</b></th><th><b>ARN format</b></th></tr>'
             f'<tr><td>Connection</td><td><p><code class="code">{HEAD}connection/x</code></p></td></tr></table>')
    return (f'<h2 id="data-catalog-resource-arns">Data Catalog ARNs</h2><p>As shown in the following table.</p>'
            f'<div class="table-container"><div class="table-contents">{table}</div></div>'
            f'<h2 id="non-catalog-resource-arns">ARNs for non-catalog objects</h2>{other if other_table else ""}')


CATALOG_ID_ROWS = [
    ["Access the default catalog in current account", "not required", ":", "not applicable",
     "GET /v1/catalogs/:/namespaces"],
    ["Access a nested catalog in a specific account", "accountId:catalog1/catalog2", "accountId:catalog1/catalog2",
     "123456789012/rmscatalog1:db1", "GET /v1/catalogs/123456789012:rmscatalog1:db1/namespaces"],
]


def catalog_id_page(rows=CATALOG_ID_ROWS, header=f.CATALOG_ID_HEADER) -> str:
    head = "".join(f"<th><p><b>{name}</b></p></th>" for name in header)
    body = "".join("<tr>" + "".join(f"<td><p>{cell}</p></td>" for cell in row) + "</tr>" for row in rows)
    return ('<h2 id="auth-glue-iceberg-rest">Authentication</h2><table><tr><th>Other</th></tr><tr><td>x</td></tr>'
            '</table><h2 id="prefix-catalog-path-parameters">Prefix and catalog path parameters</h2>'
            f'<div class="table-container"><table><thead><tr>{head}</tr></thead>{body}</table></div>')


POLICY = {"Version": "2012-10-17", "Statement": [
    {"Sid": "GlueCatalogAccess", "Effect": "Allow", "Action": "glue:GetTable", "Resource": [
        "arn:aws:glue:us-east-1:111122223333:catalog/s3tablescatalog/bucket",
        "arn:aws:glue:us-east-1:111122223333:database/s3tablescatalog/bucket/ns"]},
    {"Sid": "S3TablesAccess", "Effect": "Allow", "Action": ["s3tables:GetTable"], "Resource": ["*"]}]}
SENTENCE = ("Amazon S3 Tables table buckets appear in AWS Glue under the <code class=\"code\">s3tablescatalog</code> "
            "federated catalog, so the resource\n ARNs include the table bucket name in the catalog, database, and "
            "table paths.")


def statement_page(policy=POLICY, sentence=SENTENCE) -> str:
    listing = json.dumps(policy, indent=1).replace("{", "<span>{</span>", 1)
    root = {"Version": "2012-10-17", "Statement": [{"Sid": "GlueCatalogAccess", "Effect": "Allow",
                                                    "Action": "glue:GetTable",
                                                    "Resource": ["arn:aws:glue:r:a:catalog"]}]}
    return (f'<h3 id="aurora-analytics-iam-iceberg-glue">Iceberg through Glue</h3><pre class="programlisting">'
            f'<code class="json ">{json.dumps(root)}</code></pre>'
            f'<h4 id="aurora-analytics-iam-s3tables-glue">Access through AWS Glue Data Catalog</h4><p>Example.</p>'
            f'<pre class="programlisting"><div class="code-btn-container"></div><code class="json ">{listing}</code>'
            f'</pre><dl><dt>GlueCatalogAccess</dt><dd><p>Grants permission. {sentence} This statement is required.'
            f'</p></dd></dl>')


CREATE_DATABASE = ('aws glue create-database \\\n    --region <code class="replaceable">region</code> \\\n'
                   '    --catalog-id "account-id:s3tablescatalog/my-catalog" \\\n'
                   """    --database-input '{&quot;Name&quot;: &quot;my-database&quot;}'""")


def command_page(*listings: str) -> str:
    return ('<h2 id="add-database-s3-tables-cli">Adding a database (AWS CLI)</h2>'
            + "".join(f'<pre class="programlisting"><div class="code-btn-container"></div><code class="nohighlight">'
                      f'{listing}</code></pre>' for listing in listings))


def build(**pages: str) -> dict:
    return f.build(pages.get("arns", arn_page(CATALOG, DATABASE)), pages.get("ids", catalog_id_page()),
                   pages.get("commands", command_page(CREATE_DATABASE)), pages.get("statement", statement_page()))


def test_the_catalog_database_and_table_rows_are_copied_as_they_stand_with_their_examples():
    built = build(arns=arn_page(CATALOG, DATABASE, FEDERATED_TABLE, FUNCTION))
    assert built["arns"] == [
        {"resourceType": "Catalog", "format": "arn:aws:glue:<region>:<account-id>:catalog",
         "example": "arn:aws:glue:us-east-1:123456789012:catalog"},
        {"resourceType": "Database", "format": "arn:aws:glue:<region>:<account-id>:database/<database name>",
         "example": "arn:aws:glue:us-east-1:123456789012:database/db1"},
        {"resourceType": "Federated S3 table",
         "format": "arn:aws:glue:<region>:<account-id>:table/s3tablescatalog/<child catalog name>/<database name>/"
                   "<table name>",
         "example": "arn:aws:glue:us-east-1:123456789012:table/s3tablescatalog/amzn-s3-demo-bucket1/nsdb1/s3tbl1"}]


def test_an_arn_or_an_example_the_markup_splits_is_read_whole():
    built = build(arns=arn_page(LINK, TOP))
    assert built["arns"] == [
        {"resourceType": "Catalog link container",
         "format": "arn:aws:glue:<region>:<account-id>:catalog/<link container name>",
         "example": "arn:aws:glue:glue:us-east-1:123456789012:catalog/link-example"},
        {"resourceType": "Federated or managed catalog",
         "format": "arn:aws:glue:<region>:<account-id>:catalog/<top-level catalog name>",
         "example": "arn:aws:glue:us-east-1:123456789012:catalog/nscatalog"}]


def test_an_arn_page_that_no_longer_says_it_is_refused():
    with pytest.raises(ValueError, match="0 tables of Data Catalog ARNs"):
        build(arns=arn_page(CATALOG).replace("data-catalog-resource-arns", "other"))
    with pytest.raises(ValueError, match="gives no catalog, database or table ARN"):
        build(arns=arn_page(FUNCTION))
    no_example = ("Database", f'<p><code class="code">{HEAD}database/{R.format("database name")}</code></p>')
    with pytest.raises(ValueError, match="with no example"):
        build(arns=arn_page(CATALOG, no_example))


def test_the_catalog_id_rows_are_copied_under_their_headers():
    assert build()["catalogIds"] == [
        {"accessPattern": "Access the default catalog in current account", "catalogId": "not required",
         "prefix": ":", "exampleCatalogId": "not applicable", "exampleRoute": "GET /v1/catalogs/:/namespaces"},
        {"accessPattern": "Access a nested catalog in a specific account", "catalogId": "accountId:catalog1/catalog2",
         "prefix": "accountId:catalog1/catalog2", "exampleCatalogId": "123456789012/rmscatalog1:db1",
         "exampleRoute": "GET /v1/catalogs/123456789012:rmscatalog1:db1/namespaces"}]


def test_a_catalog_id_page_that_no_longer_says_it_is_refused():
    with pytest.raises(ValueError, match="no table of catalog IDs"):
        build(ids=catalog_id_page(header=["Access pattern", "Catalog ID", "Prefix Style", "Example default catalog ID",
                                          "Example REST route"]))
    with pytest.raises(ValueError, match="no table of catalog IDs"):
        build(ids=catalog_id_page().replace("prefix-catalog-path-parameters", "other"))
    with pytest.raises(ValueError, match="lists no catalog ID"):
        build(ids=catalog_id_page(rows=[]))
    with pytest.raises(ValueError, match="lists no catalog ID"):
        build(ids=catalog_id_page(rows=[CATALOG_ID_ROWS[0][:4]]))


def test_each_glue_command_is_copied_with_its_parameters_as_a_shell_reads_them():
    other = "aws s3tables list-table-buckets --region us-east-1"
    assert build(commands=command_page(other, CREATE_DATABASE))["commands"] == [
        {"command": "create-database", "parameters": {"--region": "region",
                                                      "--catalog-id": "account-id:s3tablescatalog/my-catalog",
                                                      "--database-input": '{"Name": "my-database"}'}}]


def test_a_command_page_that_no_longer_says_it_is_refused():
    with pytest.raises(ValueError, match="no AWS CLI command of AWS Glue"):
        build(commands=command_page("aws s3tables list-table-buckets"))
    with pytest.raises(ValueError, match="does not pair with a value each"):
        build(commands=command_page("aws glue create-database --catalog-id"))
    with pytest.raises(ValueError, match="does not pair with a value each"):
        build(commands=command_page("aws glue create-database region --catalog-id x"))


def test_the_s3_tables_statement_is_copied_with_its_sentence():
    assert build()["statement"] == {
        "sentence": "Amazon S3 Tables table buckets appear in AWS Glue under the s3tablescatalog federated catalog, "
                    "so the resource ARNs include the table bucket name in the catalog, database, and table paths.",
        "actions": ["glue:GetTable"],
        "resources": ["arn:aws:glue:us-east-1:111122223333:catalog/s3tablescatalog/bucket",
                      "arn:aws:glue:us-east-1:111122223333:database/s3tablescatalog/bucket/ns"]}


def test_a_statement_page_that_no_longer_says_it_is_refused():
    with pytest.raises(ValueError, match="no longer says what an S3 Tables catalog's resource ARNs include"):
        build(statement=statement_page(sentence="Table buckets appear in AWS Glue."))
    with pytest.raises(ValueError, match="no example statement GlueCatalogAccess"):
        build(statement=statement_page(policy={"Statement": [POLICY["Statement"][1]]}))
    with pytest.raises(ValueError, match="no longer says what an S3 Tables catalog's resource ARNs include"):
        build(statement=statement_page().replace("aurora-analytics-iam-s3tables-glue", "other"))


def test_stale_compares_everything_but_the_date():
    built = build()
    pages = (arn_page(CATALOG, DATABASE), catalog_id_page(), command_page(CREATE_DATABASE), statement_page())
    assert not f.stale(dict(built, _source={"retrieved": "2000-01-01"}), *pages)
    assert f.stale(built, arn_page(CATALOG, DATABASE, FEDERATED_TABLE), *pages[1:])
    assert f.stale(built, *pages[:2], command_page(CREATE_DATABASE.replace("my-catalog", "other")), pages[3])


def test_the_vendored_file_is_the_one_the_pages_give():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    assert vendored["_source"]["fetcher"] == "tools/aws/fetch_glue_catalog_arns.py"
    assert vendored["arns"] and all(f.ARN_RE.match(row["format"]) for row in vendored["arns"])
    assert all(set(row) == set(f.CATALOG_ID_KEYS) for row in vendored["catalogIds"])
    assert vendored["commands"] and all(f.COMMAND_RE.match("aws glue " + row["command"])
                                        for row in vendored["commands"])
    assert f.SENTENCE_RE.fullmatch(vendored["statement"]["sentence"])
