#!/usr/bin/env python3
"""Vendor what AWS's pages say about the ARNs of an AWS Glue catalog, its databases and its tables, and about the
catalog IDs that name a catalog, into tools/aws/sources/glue-catalog-arns.json, a source of the IAM tables.

The Service Reference gives Glue's catalog, database and table the formats `catalog/${CatalogName}`,
`database/${DatabaseName}` and `table/${DatabaseName}/${TableName}`, which say nothing of where a catalog other than
the account's own one puts its databases and tables. The AWS Glue Developer Guide's table of resource ARNs gives each
in a federated or nested catalog, the catalog's path between the type and the database's name:

    Federated S3 tables database
        arn:aws:glue:region:account-id:database/s3tablescatalog/child catalog name/database name
    Federated database
        arn:aws:glue:region:account-id:database/name space catalog name/child catalog name/database name

    https://docs.aws.amazon.com/glue/latest/dg/glue-specifying-resource-arns.html

Its page on the Iceberg REST endpoint gives the catalog IDs that name a catalog, and the endpoint's catalog path
parameter for each:

    Access a nested catalog in a specific account   accountId:catalog1/catalog2   ...
                                                    GET /v1/catalogs/123456789012:rmscatalog1:db1/namespaces

    https://docs.aws.amazon.com/glue/latest/dg/connect-glu-iceberg-rest.html

Its page on adding databases and tables to the S3 Tables catalog gives the AWS CLI commands that name such a catalog,
the parameter that does with its catalog ID:

    aws glue create-database --region region --catalog-id "account-id:s3tablescatalog/my-catalog" ...

    https://docs.aws.amazon.com/glue/latest/dg/create-databases-tables-s3-catalog.html

And the Aurora User Guide's IAM policy reference says what a request for a table of an S3 Tables catalog is allowed
on, beside an example policy granting glue:GetTable on it:

    Amazon S3 Tables table buckets appear in AWS Glue under the s3tablescatalog federated catalog, so the resource
    ARNs include the table bucket name in the catalog, database, and table paths.

    https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/aurora-analytics-iam-policies-reference.html

This script copies each as it stands: the ARN table's rows whose ARN is a catalog's, a database's or a table's, each
with its format and its example; the catalog path parameter table's rows; each AWS CLI command of the page on adding
databases and tables, with each parameter it passes and the value it gives it; and the Aurora guide's sentence with
the actions and resources of the example policy statement it explains. A page that no longer has them is refused, so a
reworded page fails rather than giving nothing. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_glue_catalog_arns.py           # rewrite the vendored file
    python3 tools/aws/fetch_glue_catalog_arns.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import argparse
import html
import json
import re
import shlex
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

ARN_PAGE = "https://docs.aws.amazon.com/glue/latest/dg/glue-specifying-resource-arns.html"
CATALOG_ID_PAGE = "https://docs.aws.amazon.com/glue/latest/dg/connect-glu-iceberg-rest.html"
COMMAND_PAGE = "https://docs.aws.amazon.com/glue/latest/dg/create-databases-tables-s3-catalog.html"
STATEMENT_PAGE = ("https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/"
                  "aurora-analytics-iam-policies-reference.html")
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/glue-catalog-arns.json"

# The section on the Data Catalog's ARNs, by its anchor, its table's header, and a row's ARN as the page writes it: a
# catalog's, a database's or a table's.
ARN_SECTION = 'id="data-catalog-resource-arns"'
ARN_END = 'id="non-catalog-resource-arns"'
ARN_HEADER = ["Resource type", "ARN format"]
ARN_RE = re.compile(r"^arn:aws:glue:<region>:<account-id>:(?:catalog|database/|table/)(?:[^\s<>]|<[a-z -]+>)*$")
EXAMPLE_RE = re.compile(r"\s*For example:(?P<arn>.*)", re.S)
# The section on the catalog path parameter, by its anchor, and its table's header.
CATALOG_ID_SECTION = 'id="prefix-catalog-path-parameters"'
CATALOG_ID_HEADER = ["Access pattern", "Glue catalog ID Style", "Prefix Style", "Example default catalog ID",
                     "Example REST route"]
CATALOG_ID_KEYS = ["accessPattern", "catalogId", "prefix", "exampleCatalogId", "exampleRoute"]
# An AWS CLI command of AWS Glue as a page's listing gives it, its lines continued.
COMMAND_RE = re.compile(r"^aws glue (?P<command>[a-z][a-z0-9-]*)(?: |$)")
# The Aurora guide's section on a table of an S3 Tables catalog read through Glue, by its anchor, the statement of
# its example policy that grants it, and the sentence that explains that statement.
STATEMENT_SECTION = 'id="aurora-analytics-iam-s3tables-glue"'
STATEMENT_SID = "GlueCatalogAccess"
SENTENCE_RE = re.compile(r"Amazon S3 Tables table buckets appear in AWS Glue under the \S+ federated catalog, so the "
                         r"resource ARNs include the table bucket name in the catalog, database, and table paths\.")


def text(fragment: str) -> str:
    """A fragment of a page as text, spaces collapsed."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()


def template(fragment: str) -> str:
    """A code fragment of the page with each placeholder it marks replaceable in angle brackets and no space left
    around the colons and slashes the markup breaks lines at: `arn:aws:glue:<region>:<account-id>:catalog`."""
    marked = re.sub(r'<code class="replaceable">(.*?)</code>', lambda m: "\0" + text(m.group(1)) + "\1", fragment,
                    flags=re.S)
    return re.sub(r"\s*([:/])\s*", r"\1", text(marked)).replace("\0", "<").replace("\1", ">")


def tables(page: str) -> list[list[list[str]]]:
    """Each table of a page, as its rows, each the markup of its cells."""
    return [[re.findall(r"<t[dh][^>]*>(.*?)</t[dh]>", row, re.S) for row in re.findall(r"<tr>(.*?)</tr>", table, re.S)]
            for table in re.findall(r"<table.*?</table>", page, re.S)]


def read_arns(page: str) -> list[dict]:
    """The rows of the Data Catalog section's table whose ARN is a catalog's, a database's or a table's, each with its
    format and example."""
    at, end = page.find(ARN_SECTION), page.find(ARN_END)
    found = [rows for rows in tables(page[at:end]) if rows and [text(cell) for cell in rows[0]] == ARN_HEADER] \
        if 0 <= at < end else []
    if len(found) != 1:
        raise ValueError(f"{ARN_PAGE} has {len(found)} tables of Data Catalog ARNs, not one: its layout changed")
    arns = []
    for cells in found[0][1:]:
        paragraphs = re.findall(r"<p>(.*?)</p>", cells[1], re.S) if len(cells) == 2 else []
        written = template(paragraphs[0]) if paragraphs else ""
        if not ARN_RE.match(written):
            continue
        examples = [found for found in map(EXAMPLE_RE.fullmatch, paragraphs[1:]) if found and text(found.group("arn"))]
        example = examples[0] if len(examples) == 1 else None
        if example is None:
            raise ValueError(f"{ARN_PAGE} gives {text(cells[0])} the ARN '{written}' with no example: its layout "
                             f"changed")
        arns.append({"resourceType": text(cells[0]), "format": written, "example": template(example.group("arn"))})
    if not arns:
        raise ValueError(f"{ARN_PAGE} gives no catalog, database or table ARN: its layout changed")
    return arns


def read_catalog_ids(page: str) -> list[dict]:
    """The rows of the table of the catalog path parameter's section, each cell under its header's key."""
    at = page.find(CATALOG_ID_SECTION)
    found = [rows for rows in tables(page[at:]) if rows and [text(cell) for cell in rows[0]] == CATALOG_ID_HEADER] \
        if at >= 0 else []
    if not found:
        raise ValueError(f"{CATALOG_ID_PAGE} has no table of catalog IDs and prefixes: its layout changed")
    rows = [dict(zip(CATALOG_ID_KEYS, (text(cell) for cell in cells))) for cells in found[0][1:]]
    if not rows or any(len(row) != len(CATALOG_ID_KEYS) for row in rows):
        raise ValueError(f"{CATALOG_ID_PAGE} lists no catalog ID with all of {CATALOG_ID_HEADER}: its layout changed")
    return rows


def read_commands(page: str) -> list[dict]:
    """Each AWS CLI command of AWS Glue the page's listings give, with each parameter it passes and the value it gives
    it, as a shell reads them."""
    commands = []
    for listing in re.findall(r'<pre class="programlisting">(.*?)</pre>', page, re.S):
        written = html.unescape(re.sub(r"<[^>]+>", "", listing)).replace("\\\n", " ").strip()
        command = COMMAND_RE.match(written)
        if command is None:
            continue
        words = shlex.split(written)[3:]
        if len(words) % 2 or not all(word.startswith("--") for word in words[::2]):
            raise ValueError(f"{COMMAND_PAGE} gives aws glue {command.group('command')} parameters it does not pair "
                             f"with a value each: its wording changed")
        commands.append({"command": command.group("command"),
                         "parameters": {name: re.sub(r"\s+", " ", value).strip()
                                        for name, value in zip(words[::2], words[1::2])}})
    if not commands:
        raise ValueError(f"{COMMAND_PAGE} gives no AWS CLI command of AWS Glue: its layout changed")
    return commands


def read_statement(page: str) -> dict:
    """The Aurora guide's sentence on an S3 Tables catalog's resources, with the actions and resources of the example
    policy statement it explains."""
    at = page.find(STATEMENT_SECTION)
    sentence = SENTENCE_RE.search(text(page))
    if at < 0 or sentence is None:
        raise ValueError(f"{STATEMENT_PAGE} no longer says what an S3 Tables catalog's resource ARNs include: its "
                         f"wording changed")
    listing = re.search(r'<pre class="programlisting">.*?<code[^>]*>(.*?)</code></pre>', page[at:], re.S)
    try:
        policy = json.loads(text(listing.group(1))) if listing else {}
    except json.JSONDecodeError:
        policy = {}
    statements = [s for s in policy.get("Statement", []) if s.get("Sid") == STATEMENT_SID]
    if len(statements) != 1:
        raise ValueError(f"{STATEMENT_PAGE} has no example statement {STATEMENT_SID} for an S3 Tables catalog: its "
                         f"layout changed")
    actions, resources = statements[0].get("Action"), statements[0].get("Resource")
    return {"sentence": sentence.group(0),
            "actions": [actions] if isinstance(actions, str) else actions,
            "resources": [resources] if isinstance(resources, str) else resources}


def build(arn_page: str, catalog_id_page: str, command_page: str, statement_page: str) -> dict:
    return {
        "_source": {
            "pages": [ARN_PAGE, CATALOG_ID_PAGE, COMMAND_PAGE, STATEMENT_PAGE],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The AWS Glue Developer Guide's catalog, database and table ARNs, each with its example; its "
                    "catalog IDs and the Iceberg REST endpoint's catalog path parameter for each; its AWS CLI "
                    "commands adding a database and a table to the S3 Tables catalog, with their parameters; and the "
                    "Aurora User Guide's sentence on an S3 Tables catalog's resource ARNs with the example statement "
                    "it explains, copied as they stand.",
        },
        "arns": read_arns(arn_page),
        "catalogIds": read_catalog_ids(catalog_id_page),
        "commands": read_commands(command_page),
        "statement": read_statement(statement_page),
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def fetch_all(fetch=fetch_url) -> tuple[str, str, str, str]:
    """The Glue Developer Guide's pages on resource ARNs, on the Iceberg REST endpoint and on adding databases and
    tables to the S3 Tables catalog, and the Aurora User Guide's IAM policy reference."""
    return fetch(ARN_PAGE), fetch(CATALOG_ID_PAGE), fetch(COMMAND_PAGE), fetch(STATEMENT_PAGE)


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    built = build(*pages)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the AWS Glue Developer Guide or the Aurora User Guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, *pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the AWS Glue Developer Guide and the "
                  f"Aurora User Guide do: run tools/aws/fetch_glue_catalog_arns.py and then make "
                  f"iam-request-resources-sync documented-routes-sync", file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the AWS Glue Developer Guide and the Aurora User Guide")
        return 0
    built = build(*pages)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['arns'])} ARNs, {len(built['catalogIds'])} catalog IDs, "
          f"{len(built['commands'])} commands)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
