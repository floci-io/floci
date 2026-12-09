#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/rest-routes.json from botocore's models.

A REST request is authorized by its route: `IamActionRegistry` maps the HTTP method and path to the
IAM action by these routes, and a route they do not map is left unchecked.
This vendors, for each operation of the models below, its HTTP method and request URI exactly as the
SDKs send them, plus the access-denied HTTP status of each model that declares the error: the status it models, or,
for an error botocore gives none, the one Smithy's error trait gives an error without an httpError trait, 400 for a
client error (Sign-In's, whose API reference answers AccessDeniedException with 400).
A request is the operation whose route it matches, checked as the action
`iam-authorized-actions.json` names for it, or as its own; `IamRestRouteCoverageTest` builds a
request on each route and compares the action the registry gives with that one.

Operations sharing a route are told apart by what botocore models their requests as carrying: the query
parameters and headers of the members their input requires (`requires`: S3's UploadPart, on
`PUT /{Bucket}/{Key+}` with PutObject, requires `partNumber` and `uploadId`, CopyObject the
`x-amz-copy-source` header), and a deprecated operation (`deprecated`) yields to a current one of the
same route and conditions. An operation whose every request botocore's endpoint rules send to another
service's endpoint, signed for it, is that service's (`signedElsewhere`: S3's ListDirectoryBuckets,
signed `s3express`). Within any scope, the operations of a route must leave every request one operation:
no two current ones requiring the same, and what any two require together required by one of them, the
route requiring all a request carries being its operation (`shared_routes`). The generation fails
otherwise. Supported shared-controller alternatives are generated beside the modeled URI, with
member-location overrides for the bare route, and its own method where that is not the operation's.
These alternatives describe existing Floci compatibility paths, not additional botocore operations.
A route SDKs built on an older botocore release still send beside the current one is a legacy alternative
(`LEGACY`), read from that release's own model rather than typed by hand: an operation both models hold, on
another route than the pinned model gives it, has the older route vendored as its alternative, checked as the
same action. Reading them needs the network, so a regeneration carries them over from the vendored file,
`--fetch-legacy` reads them again, and `--verify` checks the vendored ones against the release.

The models are botocore's `<model>/<apiVersion>/service-2.json` (Apache-2.0,
https://github.com/boto/botocore), located as `regen_query_services.py` locates them: the latest API version
of each, and every older one botocore ships (`olderVersions`), whose routes an SDK built on it still sends
(Lambda's 2014-11-11 `POST /2014-11-13/event-source-mappings/`, CloudFront's `/2014-05-31/distribution`), each
route checked under its own API version. Which models are read is Floci's choice and stays in this file;
each is authorized under the credential scope its own model signs requests for, read from its metadata.

An endpoint no botocore model describes is read from the AWS page that documents it (`DOCUMENTED`):
the table the page gives each operation, its REST path, IAM action and CloudTrail event, and the
operation's definition in the OpenAPI specification the row links, which gives its method and path;
or the one table a page lists every operation in, each row's route checked against the specification
the endpoint names. Nothing in it is typed by hand. Reading the page needs the network, so a
regeneration carries those routes over from the vendored file, `--fetch-documented` reads them again,
and `--verify` checks the vendored ones against the page.

Run from anywhere in the repo:
    python3 tools/aws/regen_rest_routes.py                       # rewrite the vendored file in place
    python3 tools/aws/regen_rest_routes.py --check               # exit 1 when the vendored file is stale
    python3 tools/aws/regen_rest_routes.py --fetch-documented    # also read the documented endpoints again
    python3 tools/aws/regen_rest_routes.py --fetch-legacy        # also read the legacy routes again
    python3 tools/aws/regen_rest_routes.py --verify              # exit 1 when a source differs from the vendored
"""
from __future__ import annotations

import argparse
import functools
import gzip
import json
import re
import sys
import urllib.request
from datetime import date
from html.parser import HTMLParser
from pathlib import Path

from regen_partitions import resolve_botocore_data, strip_source
from regen_query_services import VERSION_MARK, client_of, latest_model_dir, load_model, versioned_models

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/rest-routes.json"

# The botocore models Floci reads REST routes for, which is Floci's choice. Each is authorized under the credential
# scope its own model signs requests for (`credential_scope`): Payment Cryptography's data plane signs for
# `payment-cryptography`, one scope for both of its planes, and OpenSearch Service's `opensearch` model for `es`.
MODELS: tuple[str, ...] = (
    "accessanalyzer", "account", "amp", "apigateway", "apigatewayv2", "appconfig", "appconfigdata", "appintegrations",
    "appsync", "athena", "backup", "batch", "bedrock", "bedrock-agent", "bedrock-agentcore",
    "bedrock-agentcore-control", "bedrock-runtime", "cloudfront", "cloudfront-keyvaluestore", "codeartifact",
    "codeguru-reviewer", "connect", "controlcatalog", "controltower", "detective", "dlm", "dsql", "efs", "eks",
    "emr-containers", "emr-serverless", "es", "fis", "guardduty", "inspector2", "iot", "kafka", "kinesisvideo",
    "lakeformation", "lambda", "lambda-core", "lambda-microvms", "lambda-web", "macie2", "marketplace-catalog",
    "marketplace-deployment", "marketplace-discovery", "marketplace-reporting", "mq", "mwaa", "oam",
    "observabilityadmin", "opensearch", "payment-cryptography-data", "pinpoint-email", "pipes", "quicksight", "ram",
    "rds-data", "resource-explorer-2", "resource-groups", "route53", "rum", "s3", "s3control", "s3tables", "s3vectors",
    "scheduler", "securityhub", "sesv2", "signer", "signin", "sso-oidc", "xray",
)


def credential_scope(model: dict) -> str:
    """The credential scope a model's requests are signed for: its `signingName`, or its `endpointPrefix` where it
    gives none, as botocore signs them."""
    metadata = model["metadata"]
    return metadata.get("signingName") or metadata["endpointPrefix"]


@functools.cache
def scopes(data: Path) -> dict[str, str]:
    """Each model Floci reads REST routes for, with the credential scope it is authorized under."""
    return {name: credential_scope(load_model(latest_model_dir(data, name))) for name in MODELS}


# Operations a model does not serve itself. The shared tags controller serves /tags/{resourceArn} for every
# service that is a TagHandler, the ARN taking the rest of the path, and the bare /tags too. API Gateway's v1
# tag routes are the shared controller's too. A route a service's filter moves under an internal prefix is
# vendored at the model's own path all the same: IAM matches it on the path without the prefix the filter
# records (SignedServiceRoute).
SHARED_ROUTES: dict[str, frozenset[str]] = {
    "apigateway": frozenset({"TagResource", "UntagResource", "GetTags"}),
    "controltower": frozenset({"TagResource", "UntagResource", "ListTagsForResource"}),
    "fis": frozenset({"TagResource", "UntagResource", "ListTagsForResource"}),
    "resource-explorer-2": frozenset({"TagResource", "UntagResource", "ListTagsForResource"}),
    "signer": frozenset({"TagResource", "UntagResource", "ListTagsForResource"}),
}

# Endpoints no botocore model describes, each read from the AWS page that documents its operations, one table to an
# operation: its name, its type, its REST path, its IAM action, its CloudTrail event and the link to its definition in
# an OpenAPI specification. The rows of `type` are read, the operations Floci serves. AWS Glue's Iceberg REST endpoint
# serves the Apache Iceberg REST catalog's operations; the page's "AWS Glue extensions API" rows are routes Floci
# does not serve. A row is the Glue operation its CloudTrail event names, which has to be its IAM action too, and the
# endpoint is authorized under the one namespace its rows' IAM actions share.
#
# A page that lists its operations in one table (`columns`, each read by its heading) gives each row's REST path
# under the endpoint's `root` and the IAM actions it needs, and links no definition: its rows are checked against the
# `definition` instead, each method and path the page gives having to be one it defines. A row is the operation of its
# first IAM action, which has to be its first CloudTrail event too; the actions after it, which AWS also requires, are
# recorded as not checked. Amazon S3 Tables' Iceberg REST endpoint is one, and `members` says where a request of it
# carries the members its S3 Tables operation is checked on, each route taking the first source it holds: a label of
# its path, or a query parameter its definition declares. Its `{prefix}` is the table bucket's ARN, and GetConfig
# names the bucket as its `warehouse`. `resources` names the resource an operation is checked on where its route
# carries too few of them: renameTable names the table in its body alone, which nothing reads from another API's
# request, so it is checked on the tables of the bucket its `{prefix}` names.
DOCUMENTED: dict[str, dict] = {
    "glue-iceberg-rest": {
        "page": "https://docs.aws.amazon.com/glue/latest/dg/iceberg-rest-apis.html",
        "type": "Iceberg REST Catalog API",
    },
    "s3tables-iceberg-rest": {
        "page": "https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-integrating-open-source.html",
        "columns": {"operation": "Iceberg REST operation", "path": "REST path", "actions": "S3 Tables IAM action",
                    "events": "CloudTrail EventName"},
        "root": "/iceberg",
        "definition": "https://raw.githubusercontent.com/apache/iceberg/apache-iceberg-1.6.1/open-api/"
                      "rest-catalog-open-api.yaml",
        "members": {"tableBucketARN": ["{prefix}", "?warehouse"], "namespace": ["{namespace}"], "name": ["{table}"]},
        "resources": {"RenameTable": "{prefix}/table/*"},
    },
}

# Each model and the botocore release whose model of it still carries the routes SDKs built before a later move
# send. Nothing here names a route: `build_legacy` reads the release's own model and takes, for an operation both
# models hold on different routes, the older one as its alternative. Botocore's sesv2 model moved its two list
# operations from their `GET` routes to the `POST /v2/email/list-*` ones between 1.43.104 and 1.43.105, and an SDK
# built on the model before that move sends the legacy `GET`s still.
LEGACY: dict[str, str] = {
    "sesv2": "1.43.104",
}

# A definition link: https://github.com/<owner>/<repo>/blob/<ref>/<path>#L<line>, the line of the operation's method.
DEFINITION_LINK = re.compile(r"https://github\.com/([^/\s]+)/([^/\s]+)/blob/([^/\s]+)/(\S+?)\\?#L(\d+)")
DEFINITION_METHOD = re.compile(r"^    (get|post|put|delete|head|patch|options):\s*$")
DEFINITION_PATH = re.compile(r"^  (/\S*):\s*$")
DEFINITION_PARAMETER = re.compile(r"^        - name:\s*(\S+)\s*$")
DEFINITION_IN_QUERY = re.compile(r"^          in:\s*query\s*$")
PAGE_ROUTE = re.compile(r"^([A-Z]+)\s*(/\S*)$")
DEFINITION_KEY = re.compile(r"^(\s*)(?:'([^']*)'|\"([^\"]*)\"|([^\s:'\"-][^:]*)):\s*(\S.*)?$")
DEFINITION_REF = re.compile(r"^\s*\$ref:\s*'#/components/(responses|schemas)/([A-Za-z0-9_.-]+)'\s*$")
DEFINITION_ITEM = re.compile(r"^\s*-\s*(\S+)\s*$")
# An Apache Iceberg REST catalog error, the specification's ErrorModel, names these members, the ones a refusal fills.
ERROR_MODEL_MEMBERS = ("message", "type", "code")
# A definition named directly: https://raw.githubusercontent.com/<owner>/<repo>/<ref>/<path>.
RAW_DEFINITION = re.compile(r"https://raw\.githubusercontent\.com/[^/\s]+/[^/\s]+/([^/\s]+)/\S+")


def access_denied_status(model: dict) -> int | None:
    """The HTTP status of a declared AccessDenied or AccessDeniedException error: the one it models, or, for an
    exception botocore models none for, Smithy's default for an error without an httpError trait, 500 for a server
    error (`fault`) and 400 for a client one."""
    statuses = set()
    for operation in model["operations"].values():
        for reference in operation.get("errors", []):
            name = reference["shape"]
            shape = model.get("shapes", {}).get(name, {})
            error = shape.get("error", {})
            if error.get("code", name) in ("AccessDenied", "AccessDeniedException") and (
                    "httpStatusCode" in error or shape.get("exception")):
                status = error.get("httpStatusCode", 500 if shape.get("fault") else 400)
                if type(status) is not int or not 400 <= status <= 599:
                    raise SystemExit(f"error: invalid access-denied HTTP status {status!r}")
                statuses.add(status)
    if len(statuses) > 1:
        raise SystemExit(f"error: a REST model has conflicting access-denied HTTP statuses {sorted(statuses)}")
    return next(iter(statuses), None)


class PageTables(HTMLParser):
    """The rows of each table of an HTML page, each cell as its text."""

    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self.tables: list[list[list[str]]] = []
        self._row: list[str] | None = None
        self._cell: list[str] | None = None

    def handle_starttag(self, tag: str, attrs: list) -> None:
        if tag == "table":
            self.tables.append([])
        elif tag == "tr" and self.tables:
            self._row = []
        elif tag in ("td", "th") and self._row is not None:
            self._cell = []

    def handle_endtag(self, tag: str) -> None:
        if tag in ("td", "th") and self._row is not None and self._cell is not None:
            self._row.append(" ".join("".join(self._cell).split()))
            self._cell = None
        elif tag == "tr" and self._row is not None:
            self.tables[-1].append(self._row)
            self._row = None

    def handle_data(self, data: str) -> None:
        if self._cell is not None:
            self._cell.append(data)


def documented_rows(page: str) -> list[dict[str, str]]:
    """The operation tables of a page, in its order, each as its rows' first cell mapped to their second."""
    parser = PageTables()
    parser.feed(page)
    rows = []
    for table in parser.tables:
        fields = {row[0]: row[1] for row in table if len(row) == 2}
        if "Operation name" in fields:
            rows.append(fields)
    return rows


def column_rows(page: str, headings: list[str]) -> list[dict[str, str]]:
    """The rows of the page's tables headed by every one of `headings`, in its order, each as its heading's cells
    mapped to its own. A row with more or fewer cells than its heading, as one spanning cells would have, is refused
    rather than read as another row's."""
    parser = PageTables()
    parser.feed(page)
    rows = []
    for table in parser.tables:
        if not table or not set(headings) <= set(table[0]):
            continue
        for row in table[1:]:
            if len(row) != len(table[0]):
                raise SystemExit(f"error: a row of the table headed {table[0]} has {len(row)} cells: {row}")
            rows.append(dict(zip(table[0], row)))
    return rows


def raw_definition_url(link: str) -> tuple[str, int, str]:
    """The raw file a definition link names, the line it anchors, and the ref it pins."""
    match = DEFINITION_LINK.fullmatch(link.strip())
    if match is None:
        raise SystemExit(f"error: {link!r} is not a link to a line of a definition on GitHub")
    owner, repo, ref, path, line = match.groups()
    return f"https://raw.githubusercontent.com/{owner}/{repo}/{ref}/{path}", int(line), ref


def defined_route(definition: str, line: int, link: str) -> tuple[str, str]:
    """The method and path of the operation whose method key is on the line of an OpenAPI definition."""
    lines = definition.split("\n")
    method = DEFINITION_METHOD.match(lines[line - 1]) if 0 < line <= len(lines) else None
    if method is None:
        raise SystemExit(f"error: {link} does not anchor an operation's method")
    for index in range(line - 2, -1, -1):
        path = DEFINITION_PATH.match(lines[index])
        if path is not None:
            return method.group(1).upper(), path.group(1)
    raise SystemExit(f"error: {link} anchors a method under no path")


def indent_of(line: str) -> int:
    return len(line) - len(line.lstrip())


def content(line: str) -> bool:
    return bool(line.strip()) and not line.lstrip().startswith("#")


def block_end(lines: list[str], index: int) -> int:
    """The line past the block of the key on line `index` of an OpenAPI definition: the next line no deeper."""
    end = index + 1
    while end < len(lines) and (not content(lines[end]) or indent_of(lines[end]) > indent_of(lines[index])):
        end += 1
    return end


def definition_child(lines: list[str], start: int, end: int, key: str) -> int | None:
    """The line of `key` among the keys of the shallowest indent in lines `start` to `end` of a definition."""
    keyed = [index for index in range(start, end) if content(lines[index])]
    if not keyed:
        return None
    depth = min(indent_of(lines[index]) for index in keyed)
    for index in keyed:
        match = DEFINITION_KEY.match(lines[index])
        if indent_of(lines[index]) == depth and match is not None \
                and next(group for group in match.groups()[1:4] if group is not None) == key:
            return index
    return None


def definition_path(lines: list[str], index: int, *keys: str) -> int | None:
    """The line the keys lead to from the block of the key on line `index` (the document itself when -1)."""
    for key in keys:
        end = len(lines) if index < 0 else block_end(lines, index)
        index = definition_child(lines, index + 1, end, key)
        if index is None:
            return None
    return index


def definition_ref(lines: list[str], index: int | None, kind: str) -> str | None:
    """The component of `kind` the block of the key on line `index` names by its `$ref`."""
    if index is None:
        return None
    for line in lines[index + 1:block_end(lines, index)]:
        match = DEFINITION_REF.match(line)
        if match is not None and match.group(1) == kind:
            return match.group(2)
    return None


def forbidden_response(definition: str, line: int, link: str) -> str:
    """The response component the operation whose method key is on the line answers a 403 with."""
    lines = definition.split("\n")
    name = definition_ref(lines, definition_path(lines, line - 1, "responses", "403"), "responses")
    if name is None:
        raise SystemExit(f"error: {link} answers no 403 with a response component")
    return name


def access_denied(definition: str, response: str, link: str) -> dict:
    """How the definition's 403 response component answers a refused request: its status, and its error wrapper member,
    the member of its body holding the specification's ErrorModel, whose members a refusal fills."""
    lines = definition.split("\n")
    wrapper = definition_ref(lines, definition_path(lines, -1, "components", "responses", response, "content",
                                                    "application/json", "schema"), "schemas")
    if wrapper is None:
        raise SystemExit(f"error: {link}: the response {response} names no JSON schema")
    wrapper_line = definition_path(lines, -1, "components", "schemas", wrapper)
    required = definition_items(lines, definition_path(lines, -1, "components", "schemas", wrapper, "required"))
    if wrapper_line is None or len(required) != 1:
        raise SystemExit(f"error: {link}: the schema {wrapper} does not wrap one member")
    member = required[0]
    model = definition_ref(lines, definition_path(lines, wrapper_line, "properties", member), "schemas")
    members = definition_items(lines, definition_path(lines, -1, "components", "schemas", model or "", "required"))
    if model is None or not set(ERROR_MODEL_MEMBERS) <= set(members):
        raise SystemExit(f"error: {link}: the schema {wrapper} does not wrap an error requiring "
                         f"{', '.join(ERROR_MODEL_MEMBERS)} in {member}")
    return {"status": 403, "response": response, "errorWrapperMember": member}


def definition_items(lines: list[str], index: int | None) -> list[str]:
    """The items of the list under the key on line `index`."""
    if index is None:
        return []
    return [match.group(1) for match in (DEFINITION_ITEM.match(line) for line in lines[index + 1:block_end(lines, index)])
            if match is not None]


def defined_routes(definition: str) -> dict[tuple[str, str], set[str]]:
    """The method and path of every operation an OpenAPI definition defines, each with the query parameters it declares
    in place."""
    routes = {}
    path = route = parameter = None
    for line in definition.split("\n"):
        defined = DEFINITION_PATH.match(line)
        if defined is not None:
            path, route = defined.group(1), None
            continue
        method = DEFINITION_METHOD.match(line)
        if method is not None and path is not None:
            route = (method.group(1).upper(), path)
            routes[route] = set()
            continue
        named = DEFINITION_PARAMETER.match(line)
        if named is not None:
            parameter = named.group(1)
        elif route is not None and parameter is not None and DEFINITION_IN_QUERY.match(line):
            routes[route].add(parameter)
    return routes


def documented_route(page_route: str, defined_path: str) -> tuple[str, str, list[str] | None, bool]:
    """The route of a documented operation: its definition's path under the root and the prefix the page's REST path
    gives it, the definition's `{prefix}` taking the segments the page puts in its place. Returns the page's method,
    the route, the prefix's segments (None when the definition has none), and whether the page's path past the prefix
    differs from the definition's in a literal segment or in length."""
    match = PAGE_ROUTE.match(page_route.strip())
    if match is None:
        raise SystemExit(f"error: {page_route!r} is no method and path")
    page_method, page_path = match.groups()
    page = page_path.strip("/").split("/")
    defined = defined_path.strip("/").split("/")
    if "v1" not in page or not defined or defined[0] != "v1":
        raise SystemExit(f"error: {page_route!r} and {defined_path!r} do not share a /v1 root")
    root, page_rest, defined_rest = page[:page.index("v1")], page[page.index("v1") + 1:], defined[1:]
    prefix = None
    if defined_rest and defined_rest[0] == "{prefix}":
        defined_rest = defined_rest[1:]
        span = len(page_rest) - len(defined_rest)
        if span < 1:
            raise SystemExit(f"error: {page_route!r} gives {defined_path!r} no prefix")
        prefix, page_rest = page_rest[:span], page_rest[span:]
    differs = len(page_rest) != len(defined_rest) or any(
        not (re.fullmatch(r"\{[^}]+}", ours) and re.fullmatch(r"\{[^}]+}", theirs)) and ours != theirs
        for ours, theirs in zip(page_rest, defined_rest))
    route = "/" + "/".join(root + ["v1"] + (prefix or []) + defined_rest)
    return page_method, route, prefix, differs


def fetch_bytes(url: str) -> bytes:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-aws-data-generator"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read()


def fetch_url(url: str) -> str:
    return fetch_bytes(url).decode("utf-8")


def build_documented(spec: dict[str, str], fetch=fetch_url) -> dict:
    """The routes of a documented endpoint, read from its page and the definitions its rows link: one per Glue
    operation, its first row in the page's order the route and the others its alternatives, with their method where
    it is not the route's. Where the page's REST path differs from the definition its row links, the definition's
    method and path are taken and the difference recorded. The endpoint is authorized under the namespace its rows' IAM
    actions share. A page that lists its operations in one table is read by `build_tabulated`."""
    if "columns" in spec:
        return build_tabulated(spec, fetch)
    rows = [row for row in documented_rows(fetch(spec["page"])) if row.get("Type") == spec["type"]]
    if not rows:
        raise SystemExit(f"error: {spec['page']} documents no operation of type {spec['type']!r}")
    namespaces = {row.get("IAM action", "").split(":", 1)[0] for row in rows}
    if len(namespaces) != 1:
        raise SystemExit(f"error: {spec['page']} gives its operations IAM actions of more than one namespace "
                         f"{sorted(namespaces)}")
    scope = namespaces.pop()
    definitions: dict[str, str] = {}
    refs = set()
    prefixes = set()
    differences = []
    operations: dict[str, dict] = {}
    refusals: dict[str, dict] = {}
    for row in rows:
        name = row["Operation name"]
        action, event = row.get("IAM action", ""), row.get("CloudTrail event", "")
        if action != event or not action.startswith(scope + ":"):
            raise SystemExit(f"error: {name} on {spec['page']}: its IAM action {action!r} is not its CloudTrail "
                             f"event {event!r} in {scope}")
        raw, line, ref = raw_definition_url(row.get("Open API definition", ""))
        if raw not in definitions:
            definitions[raw] = fetch(raw)
        refs.add(ref)
        method, defined = defined_route(definitions[raw], line, row["Open API definition"])
        response = forbidden_response(definitions[raw], line, row["Open API definition"])
        if response not in refusals:
            refusals[response] = access_denied(definitions[raw], response, row["Open API definition"])
        page_method, route, prefix, differs = documented_route(row.get("REST path", ""), defined)
        if prefix is not None:
            prefixes.add("/".join(prefix))
        if differs or page_method != method:
            differences.append(f"{name}: the page gives {row['REST path']}, its definition {method} {defined}")
        operation = action.split(":", 1)[1]
        if operation not in operations:
            operations[operation] = {"method": method, "requestUri": route}
        else:
            # An alternative says where it locates the members its path no longer holds: none, here.
            alternative = {"requestUri": route, "located": {}} if method == operations[operation]["method"] \
                else {"method": method, "requestUri": route, "located": {}}
            operations[operation].setdefault("alternatives", []).append(alternative)
    if len(prefixes) > 1 or len(refs) > 1:
        raise SystemExit(f"error: {spec['page']} gives its routes more than one prefix {sorted(prefixes)} or "
                         f"definition {sorted(refs)}")
    if len(refusals) != 1:
        raise SystemExit(f"error: {spec['page']} links operations answering a 403 with more than one response "
                         f"{sorted(refusals)}")
    return {
        "credentialScope": scope,
        "apiVersion": next(iter(refs)),
        "documented": {"page": spec["page"], "definitions": sorted(definitions), "pageDiffers": differences,
                       "accessDenied": next(iter(refusals.values())), "retrieved": date.today().isoformat()},
        "operations": dict(sorted(operations.items())),
    }


def build_tabulated(spec: dict, fetch=fetch_url) -> dict:
    """The routes of a documented endpoint whose page lists its operations in one table, authorized under the namespace
    its rows' IAM actions share: one per operation of a row's first IAM action, its first row in the page's order the
    route and the others its alternatives, each under the endpoint's root at the path the page gives, which its
    definition has to define for the method the page gives, and each saying where it locates the members `members`
    names. The IAM actions a row gives after its first are recorded as not checked."""
    columns = spec["columns"]
    rows = column_rows(fetch(spec["page"]), list(columns.values()))
    if not rows:
        raise SystemExit(f"error: {spec['page']} lists no operation under the headings {sorted(columns.values())}")
    namespaces = {action.strip().split(":", 1)[0] for row in rows for action in row[columns["actions"]].split(",")}
    if len(namespaces) != 1:
        raise SystemExit(f"error: {spec['page']} gives its operations IAM actions of more than one namespace "
                         f"{sorted(namespaces)}")
    scope = namespaces.pop()
    reference = RAW_DEFINITION.fullmatch(spec["definition"])
    if reference is None:
        raise SystemExit(f"error: {spec['definition']!r} is not a raw definition on GitHub")
    defined = defined_routes(fetch(spec["definition"]))
    operations: dict[str, dict] = {}
    unchecked = []
    for row in rows:
        name = row[columns["operation"]]
        actions = [action.strip() for action in row[columns["actions"]].split(",")]
        events = [event.strip() for event in row[columns["events"]].split(",")]
        if actions[0] != events[0]:
            raise SystemExit(f"error: {name} on {spec['page']}: its first IAM action {actions[0]!r} is not its first "
                             f"CloudTrail event {events[0]!r}")
        match = PAGE_ROUTE.match(row[columns["path"]].strip())
        if match is None or (match.group(1), match.group(2)) not in defined:
            raise SystemExit(f"error: {name} on {spec['page']}: {row[columns['path']]!r} is no route "
                             f"{spec['definition']} defines")
        method, path = match.groups()
        located = route_members(spec["members"], path, defined[(method, path)])
        if len(actions) > 1:
            unchecked.append(f"{name}: {', '.join(actions[1:])}")
        operation = actions[0].split(":", 1)[1]
        route = {"requestUri": spec["root"] + path, "located": located}
        if operation not in operations:
            operations[operation] = {"method": method, **route}
        elif method == operations[operation]["method"]:
            operations[operation].setdefault("alternatives", []).append(route)
        else:
            operations[operation].setdefault("alternatives", []).append({"method": method, **route})
    for operation, resource in spec.get("resources", {}).items():
        route = operations.get(operation)
        label = re.match(r"\{[^{}/+]+}", resource)
        if route is None or label is None or label.group(0) not in route["requestUri"] or "alternatives" in route:
            raise SystemExit(f"error: {spec['page']} lists no one route of {operation} {resource!r} names a label of")
        route["resource"] = resource
    return {
        "credentialScope": scope,
        "apiVersion": reference.group(1),
        "documented": {"page": spec["page"], "definitions": [spec["definition"]], "notChecked": unchecked,
                       "retrieved": date.today().isoformat()},
        "operations": dict(sorted(operations.items())),
    }


def route_members(members: dict[str, list[str]], path: str, query: set[str]) -> dict[str, str]:
    """Where a route of `path` locates each member: the first of its sources the route holds, a label of its path or
    one of the `query` parameters its definition declares; a member none of whose sources it holds it does not
    locate."""
    labels = set(re.findall(r"\{[^}]+}", path))
    located = {}
    for member, sources in members.items():
        source = next((source for source in sources if source in labels or source[1:] in query
                       and source.startswith("?")), None)
        if source is not None:
            located[member] = source
    return dict(sorted(located.items()))


def carried_documented(current: str) -> dict[str, dict]:
    """The documented endpoints' routes the vendored file holds, each the endpoint `DOCUMENTED` reads from the same
    page, with the routes a request can match."""
    models = json.loads(current).get("models", {}) if current.strip() else {}
    carried = {}
    for name, spec in DOCUMENTED.items():
        model = models.get(name)
        if model is None:
            raise SystemExit(f"error: the vendored file has no routes of {name}: run with --fetch-documented")
        if not model.get("credentialScope") or model.get("documented", {}).get("page") != spec["page"]:
            raise SystemExit(f"error: the vendored routes of {name} are not read from {spec['page']}: run with "
                             f"--fetch-documented")
        if "definition" in spec and model["documented"].get("definitions") != [spec["definition"]]:
            raise SystemExit(f"error: the vendored routes of {name} are not checked against {spec['definition']}: "
                             f"run with --fetch-documented")
        operations = model.get("operations")
        if not operations or not all(isinstance(route, dict) and route.get("method") in METHODS
                                     and str(route.get("requestUri", "")).startswith("/")
                                     for route in operations.values()):
            raise SystemExit(f"error: the vendored routes of {name} are malformed: run with --fetch-documented")
        carried[name] = model
    return carried


METHODS = ("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS")


def model_at(name: str, release: str, api_version: str, fetch=fetch_bytes) -> dict:
    """The model of `name` as botocore `release` stores it, gunzipped when that release gzips its data."""
    url = f"https://raw.githubusercontent.com/boto/botocore/{release}/botocore/data/{name}/{api_version}/service-2.json"
    try:
        body = fetch(url)
    except OSError as error:
        raise SystemExit(f"error: botocore {release} holds no {name} model: {error}")
    if body[:2] == b"\x1f\x8b":
        body = gzip.decompress(body)
    try:
        return json.loads(body.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as error:
        raise SystemExit(f"error: {url} is no JSON model of {name}: {error}")


def build_legacy(name: str, release: str, model: dict, fetch=fetch_bytes) -> dict:
    """The legacy routes of `name`, read from botocore `release`: an operation both models hold, on another route
    than the pinned model gives it, has the release's route vendored as its alternative, so a request of the route
    an SDK built before the move sends is checked as the operation's action. No route is typed by hand."""
    older = model_at(name, release, model["metadata"]["apiVersion"], fetch)
    routes = {}
    for operation, spec in older.get("operations", {}).items():
        current = model["operations"].get(operation)
        if current is None or "http" not in spec:
            continue
        moved = spec["http"]["method"], spec["http"]["requestUri"]
        if moved != (current["http"]["method"], current["http"]["requestUri"]):
            routes[operation] = [{"method": moved[0], "requestUri": moved[1]}]
    return {"release": release, "routes": dict(sorted(routes.items())), "retrieved": date.today().isoformat()}


def carried_legacy(current: str, models: dict[str, dict]) -> dict[str, dict]:
    """The legacy routes the vendored file holds, each read from the release `LEGACY` names, so a regeneration
    needs no network. The only place a legacy route is checked: `build_legacy` reads routes from a botocore model,
    which gives no other, while the vendored block is what anyone can edit."""
    vendored = json.loads(current).get("models", {}) if current.strip() else {}
    carried = {}
    for name, release in LEGACY.items():
        block = vendored.get(name, {}).get("legacyRoutes")
        if block is None:
            raise SystemExit(f"error: the vendored file holds no legacy routes of {name}: run with --fetch-legacy")
        if block.get("release") != release:
            raise SystemExit(f"error: the legacy routes of {name} are read from botocore {block.get('release')}, "
                             f"not {release}: run with --fetch-legacy")
        operations = models.get(name, {}).get("operations", {})
        routes = block.get("routes")
        if not isinstance(routes, dict):
            raise SystemExit(f"error: the legacy routes of {name} are no operation-to-routes object: run with "
                             f"--fetch-legacy")
        for operation, each in routes.items():
            if operation not in operations:
                raise SystemExit(f"error: {name} holds no operation the legacy routes name: {operation}")
            if not isinstance(each, list) or not each or not all(
                    isinstance(route, dict) and route.get("method") in METHODS
                    and str(route.get("requestUri", "")).startswith("/") for route in each):
                raise SystemExit(f"error: a legacy route of {name}.{operation} names no method a REST request "
                                 f"carries or no absolute path: run with --fetch-legacy")
        carried[name] = {"release": release, "routes": dict(sorted(routes.items())),
                         "retrieved": block.get("retrieved", "")}
    return carried


def build(models: dict[str, dict], provenance: str, documented: dict[str, dict] | None = None,
          elsewhere: dict[str, dict[str, str]] | None = None, legacy: dict[str, dict] | None = None) -> dict:
    """The vendored document from each loaded model, the routes of each documented endpoint, and the legacy routes
    of each model `LEGACY` names. `elsewhere` gives each model's operations signed for another service
    (`signed_elsewhere`)."""
    routes = {}
    denial_statuses = {}
    for name in sorted(models, key=lambda key: (client_of(key), key != client_of(key), key)):
        model = models[name]
        if model["metadata"].get("protocol") not in ("rest-json", "rest-xml"):
            raise SystemExit(f"error: {name} is not a REST model")
        if name != client_of(name):
            older = routes[client_of(name)]
            if credential_scope(model) != older["credentialScope"]:
                raise SystemExit(f"error: {name} is signed for {credential_scope(model)}, not for "
                                 f"{older['credentialScope']} as its latest API version is")
            # An operation the latest version's endpoint rules sign for another service is that service's in every
            # version: botocore ships endpoint rules for the latest alone.
            older.setdefault("olderVersions", {})[model["metadata"]["apiVersion"]] = {
                "operations": model_routes(client_of(name), model, (elsewhere or {}).get(client_of(name), {}), None)}
            denial_status(name, model, denial_statuses, older)
            continue
        signed = (elsewhere or {}).get(name, {})
        held = (legacy or {}).get(name)
        routes[name] = {
            "credentialScope": credential_scope(model),
            "apiVersion": model["metadata"]["apiVersion"],
            "operations": model_routes(name, model, signed, held),
        }
        if held:
            routes[name]["legacyRoutes"] = {"release": held["release"], "routes": held["routes"],
                                            "retrieved": held.get("retrieved", "")}
        if signed:
            routes[name]["signedElsewhere"] = dict(sorted(signed.items()))
        denial_status(name, model, denial_statuses, routes[name])
    for name, entry in routes.items():
        told_apart(name, entry, models)
    for name, model in (documented or {}).items():
        if name in routes:
            raise SystemExit(f"error: {name} is both a botocore model and a documented endpoint")
        routes[name] = model
    routes = dict(sorted(routes.items()))
    with_conditions(routes, models)
    shared = shared_routes(routes)
    if shared:
        raise SystemExit("error: one route names more than one operation a request cannot tell apart: "
                         + "; ".join(shared))
    return {
        "_source": {
            "generator": "tools/aws/regen_rest_routes.py",
            "botocore": provenance,
        },
        "models": routes,
    }


def model_routes(name: str, model: dict, signed: dict[str, str], held: dict | None) -> dict[str, dict]:
    """The route of each operation of the model, an API version of `name`, but those signed for another service: with
    its legacy alternatives (`held`), and the bare `/tags` route for a shared tags route of `name`."""
    shared = SHARED_ROUTES.get(name, frozenset())
    operations = {}
    for operation in sorted(model["operations"]):
        if operation in signed:
            continue
        http = model["operations"][operation]["http"]
        request_uri = http["requestUri"]
        if operation in shared:
            # A tags route names its resource as an ARN, which holds slashes: the label has to
            # span them or the route matches no tag request at all.
            request_uri = re.sub(r"\{([^}]*[Aa]rn[^}]*)}", r"{\1+}", request_uri)
        route = {"method": http["method"], "requestUri": request_uri}
        if held and operation in held["routes"]:
            route["alternatives"] = [legacy_alternative(each, http["method"]) for each in held["routes"][operation]]
        if operation in shared:
            route.setdefault("alternatives", []).append(bare_tags_route(http["method"]))
        operations[operation] = route
    return operations


def denial_status(name: str, model: dict, statuses: dict[str, int], entry: dict) -> None:
    """Record the access-denied HTTP status the model declares, one per credential scope, on its entry."""
    status = access_denied_status(model)
    if status is None:
        return
    scope = credential_scope(model)
    if scope in statuses and statuses[scope] != status:
        raise SystemExit(f"error: REST models of {scope} have conflicting access-denied HTTP statuses")
    statuses[scope] = status
    if name == client_of(name):
        entry["accessDeniedStatus"] = status
    elif entry.get("accessDeniedStatus", status) != status:
        raise SystemExit(f"error: {name} has another access-denied HTTP status than its latest API version")


def told_apart(name: str, entry: dict, models: dict[str, dict]) -> None:
    """Leaves out of a model's older API versions each route a newer version gives the same operation alike, requiring
    the same query parameters and headers (`required_members`), which no request could tell apart from the newer one's,
    and a version left with none."""
    taken = {matched(models[name], operation, route) for operation, route in entry["operations"].items()}
    for version in sorted(entry.get("olderVersions", {}), reverse=True):
        operations = entry["olderVersions"][version]["operations"]
        for operation, route in list(operations.items()):
            key = matched(models[f"{name}{VERSION_MARK}{version}"], operation, route)
            if key in taken:
                del operations[operation]
            taken.add(key)
        if not operations:
            del entry["olderVersions"][version]
    if "olderVersions" in entry and not entry["olderVersions"]:
        del entry["olderVersions"]


def matched(model: dict, operation: str, route: dict) -> tuple:
    """What a request of the operation on its route matches by: the operation, the route as `route_key` gives it, and
    the query parameters and headers the model's input requires (`required_members`)."""
    required = required_members(model, operation)
    return (operation, route_key(route["method"], route["requestUri"]),
            tuple(required.get("query", [])), tuple(required.get("headers", [])))


def versions_of(entry: dict) -> list[tuple[str | None, dict[str, dict]]]:
    """The operations of a model's entry, by the key of the API version they are of: None for its latest, each older
    one by its API version."""
    return [(None, entry["operations"])] + [(version, older["operations"])
                                            for version, older in entry.get("olderVersions", {}).items()]


def required_members(model: dict, operation: str) -> dict[str, list[str]]:
    """The query parameters and headers of the members the operation's input requires, as botocore models it."""
    spec = model["operations"][operation]
    shape = model.get("shapes", {}).get(spec.get("input", {}).get("shape", ""), {})
    required = set(shape.get("required", []))
    located = [(member.get("location"), member.get("locationName", member_name))
               for member_name, member in shape.get("members", {}).items() if member_name in required]
    query = sorted(where for location, where in located if location == "querystring")
    headers = sorted(where.lower() for location, where in located if location == "header")
    return {**({"query": query} if query else {}), **({"headers": headers} if headers else {})}


def with_conditions(routes: dict[str, dict], models: dict[str, dict]) -> None:
    """Each operation of a route that names several within its scope given what botocore models its request as
    carrying: the query parameters and headers of the members its input requires (`requires`), and whether botocore
    marks it `deprecated`. One operation in several models of a scope, on one route, is one operation."""
    named: dict[tuple, list[tuple[str, str, dict]]] = {}
    for name, model in routes.items():
        for version, operations in versions_of(model):
            key_of = name if version is None else f"{name}{VERSION_MARK}{version}"
            for operation, route in operations.items():
                key = (model["credentialScope"],) + route_key(route["method"], route["requestUri"])
                named.setdefault(key, []).append((key_of, operation, route))
    for operations in named.values():
        if len({operation for _, operation, _ in operations}) < 2:
            continue
        for name, operation, route in operations:
            if name not in models:
                continue
            requires = required_members(models[name], operation)
            if requires:
                route["requires"] = requires
            if models[name]["operations"][operation].get("deprecated"):
                route["deprecated"] = True


def signed_elsewhere(models: dict[str, dict], rulesets: dict[str, dict], partitions: dict | None) -> dict[str, dict]:
    """The operations of each model that botocore's endpoint rules send, for every request, to another service's
    endpoint, signed for it: those whose static context parameters (`staticContextParams`) alone choose the endpoint,
    no member of their own bound to one (`contextParam`), and whose endpoint's auth scheme names another signing name
    than the model's. S3's ListDirectoryBuckets goes to s3express-control, signed `s3express`; WriteGetObjectResponse
    to its own endpoint, signed `s3-object-lambda`. Resolved by botocore's own endpoint provider, in us-east-1."""
    if partitions is None:
        return {}
    from botocore.endpoint_provider import EndpointProvider  # pinned botocore (tools/aws/requirements.txt)
    found: dict[str, dict[str, str]] = {}
    for name, model in sorted(models.items()):
        if name not in rulesets:
            continue
        provider = EndpointProvider(rulesets[name], partitions)
        own = model["metadata"].get("signingName", model["metadata"].get("endpointPrefix"))
        for operation, spec in sorted(model["operations"].items()):
            static = {key: value["value"] for key, value in (spec.get("staticContextParams") or {}).items()}
            shape = model.get("shapes", {}).get(spec.get("input", {}).get("shape", ""), {})
            if not static or any("contextParam" in member for member in shape.get("members", {}).values()):
                continue
            endpoint = provider.resolve_endpoint(Region="us-east-1", **static)
            schemes = endpoint.properties.get("authSchemes") or []
            signing = schemes[0].get("signingName", own) if schemes else own
            if signing != own:
                found.setdefault(name, {})[operation] = signing
    return found


def load_rulesets(data: Path) -> tuple[dict[str, dict], dict | None]:
    """Each model's botocore endpoint rule set, where it has one, and botocore's partitions."""
    rulesets = {}
    for name in MODELS:
        directory = latest_model_dir(data, name)
        for file in ("endpoint-rule-set-1.json", "endpoint-rule-set-1.json.gz"):
            path = directory / file
            if path.is_file():
                opener = gzip.open if file.endswith(".gz") else open
                with opener(path, "rt", encoding="utf-8") as f:
                    rulesets[name] = json.load(f)
                break
    partitions = data / "partitions.json"
    return rulesets, json.loads(partitions.read_text(encoding="utf-8")) if partitions.is_file() else None


def legacy_alternative(legacy: dict[str, str], modelled_method: str) -> dict:
    """The alternative a legacy route is checked as: the members its path holds none of, its own method where that
    is not the operation's. `carried_legacy` is where a vendored legacy route is checked."""
    alternative = {"requestUri": legacy["requestUri"], "located": {}}
    return alternative if legacy["method"] == modelled_method else {"method": legacy["method"], **alternative}


def bare_tags_route(method: str) -> dict:
    """The bare `/tags` route SharedTagsController also serves for a shared tags route of the method, with where it
    reads the ARN: a tagging request is a POST whose body names it, whether the service tags with POST or with
    PUT, and a GET or DELETE names it in its query. A route of another method than the operation's says so."""
    bare = "POST" if method in ("POST", "PUT") else method
    route = {"requestUri": "/tags", "located": {"resourceArn": "body" if bare == "POST" else "?resourceArn"}}
    return route if bare == method else {"method": bare, **route}


def route_key(method: str, request_uri: str) -> tuple:
    """A route as a request matches it: its method, its path's segments with every label alike, and its query."""
    path, _, query = request_uri.partition("?")
    segments = tuple("{+}" if re.fullmatch(r"\{[^}]+\+}", segment) else re.sub(r"\{[^}]+}", "{}", segment)
                     for segment in path.strip("/").split("/"))
    return method, segments, tuple(sorted(query.split("&"))) if query else ()


def shared_routes(routes: dict[str, dict]) -> list[str]:
    """The routes that name operations a request cannot tell apart within a scope. Operations of one method, path and
    query are told apart by what their requests must carry (`requires`), the route requiring all a request carries
    being its operation; so no two of them may require the same, unless all but one are deprecated, and what any two
    require together must be what one of them requires: then the operations a request satisfies always include one
    requiring all the others do. S3's PutObject, CopyObject (`x-amz-copy-source`), UploadPart (`partNumber` and
    `uploadId`) and UploadPartCopy (all three) qualify; two operations requiring `a` and `b`, with none requiring both,
    do not."""
    grouped: dict[tuple, dict[frozenset, list[tuple[str, bool]]]] = {}
    for name, model in routes.items():
        for operation, route in [each for _, operations in versions_of(model) for each in operations.items()]:
            for variant in [route, *route.get("alternatives", [])]:
                requires = route.get("requires", {}) if variant is route else {}
                key = (model["credentialScope"],) + route_key(variant.get("method", route["method"]),
                                                              variant["requestUri"])
                needs = frozenset([f"?{parameter}" for parameter in requires.get("query", [])]
                                  + [f"{header}:" for header in requires.get("headers", [])])
                entry = (operation, variant is route and bool(route.get("deprecated")))
                operations = grouped.setdefault(key, {}).setdefault(needs, [])
                if entry not in operations:
                    operations.append(entry)
    found = []
    for key, by_needs in sorted(grouped.items()):
        named = sorted({operation for operations in by_needs.values() for operation, _ in operations})
        if len(named) < 2:
            continue
        same = [operations for operations in by_needs.values()
                if len({operation for operation, _ in operations}) > 1
                and len({operation for operation, deprecated in operations if not deprecated}) != 1]
        unjoined = [(a, b) for a in by_needs for b in by_needs if (a | b) not in by_needs]
        if same or unjoined:
            found.append(f"{key[0]} {key[1]} {'/'.join(key[2])}: {', '.join(named)}")
    return found


def load_models(data: Path) -> dict[str, dict]:
    """Every API version of each model Floci reads REST routes for (`versioned_models`)."""
    return {key: model for name in MODELS for key, model in versioned_models(data, name).items()}


def render(doc: dict) -> str:
    """The document with one operation to a line, so a model's routes read as a table."""
    lines = ["{", f'  "_source": {json.dumps(doc["_source"])},', '  "models": {']
    models = list(doc["models"].items())
    for index, (name, model) in enumerate(models):
        lines.append(f"    {json.dumps(name)}: {{")
        lines.append(f'      "credentialScope": {json.dumps(model["credentialScope"])},')
        lines.append(f'      "apiVersion": {json.dumps(model["apiVersion"])},')
        if "accessDeniedStatus" in model:
            lines.append(f'      "accessDeniedStatus": {model["accessDeniedStatus"]},')
        if "documented" in model:
            lines.append(f'      "documented": {json.dumps(model["documented"])},')
        if "legacyRoutes" in model:
            lines.append(f'      "legacyRoutes": {json.dumps(model["legacyRoutes"])},')
        if "signedElsewhere" in model:
            lines.append(f'      "signedElsewhere": {json.dumps(model["signedElsewhere"])},')
        if "olderVersions" in model:
            lines.append('      "olderVersions": {')
            older = list(model["olderVersions"].items())
            for position, (version, entry) in enumerate(older):
                lines.append(f"        {json.dumps(version)}: {{")
                lines.append('          "operations": {')
                lines += operation_lines(entry["operations"], " " * 12)
                lines.append("          }")
                lines.append("        }" + ("," if position < len(older) - 1 else ""))
            lines.append("      },")
        lines.append('      "operations": {')
        lines += operation_lines(model["operations"], " " * 8)
        lines.append("      }")
        lines.append("    }" + ("," if index < len(models) - 1 else ""))
    lines += ["  }", "}"]
    return "\n".join(lines) + "\n"


def operation_lines(operations: dict[str, dict], indent: str) -> list[str]:
    """One line to an operation's route, the last without a comma."""
    items = list(operations.items())
    return [f"{indent}{json.dumps(operation)}: {json.dumps(route)}{',' if position < len(items) - 1 else ''}"
            for position, (operation, route) in enumerate(items)]


def verify_documented(vendored: dict[str, dict], fetch=fetch_url) -> int:
    """Whether each documented endpoint's page and definitions still give the vendored routes, the retrieval date
    aside."""
    stale = []
    for name, spec in DOCUMENTED.items():
        fresh = build_documented(spec, fetch)
        ours = json.loads(json.dumps(vendored[name]))
        ours["documented"].pop("retrieved", None)
        fresh["documented"].pop("retrieved", None)
        if ours != fresh:
            stale.append(name)
    for name in stale:
        print(f"error: the routes {DOCUMENTED[name]['page']} documents differ from the vendored {name}: run with "
              f"--fetch-documented", file=sys.stderr)
    if not stale:
        print(f"{len(DOCUMENTED)} documented endpoint(s) match their AWS pages")
    return 1 if stale else 0


def verify_legacy(vendored: dict[str, dict], models: dict[str, dict], fetch=fetch_bytes) -> int:
    """Whether each release `LEGACY` names still gives the vendored legacy routes, the retrieval date aside."""
    stale = []
    for name, release in LEGACY.items():
        fresh = build_legacy(name, release, models[name], fetch)
        ours = json.loads(json.dumps(vendored.get(name, {}).get("legacyRoutes", {})))
        ours.pop("retrieved", None)
        fresh.pop("retrieved", None)
        if ours != fresh:
            stale.append(name)
    for name in stale:
        print(f"error: botocore {LEGACY[name]} gives other legacy routes of {name} than the vendored: run with "
              f"--fetch-legacy", file=sys.stderr)
    if not stale:
        print(f"{len(LEGACY)} model(s) match the legacy routes of their botocore release")
    return 1 if stale else 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--check", action="store_true", help="exit 1 when the vendored file differs from a fresh generation")
    parser.add_argument("--fetch-documented", action="store_true",
                        help="online: read the documented endpoints' routes again from their AWS pages")
    parser.add_argument("--fetch-legacy", action="store_true",
                        help="online: read the legacy routes again from the botocore release each is read from")
    parser.add_argument("--verify", action="store_true",
                        help="online: exit 1 when a source gives other routes than the vendored")
    parser.add_argument("--botocore-data", type=Path, help="botocore data directory")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)

    current = args.output.read_text(encoding="utf-8") if args.output.exists() else ""
    data, provenance = resolve_botocore_data(args.botocore_data)
    models = load_models(data)
    if args.verify:
        vendored = json.loads(current).get("models", {}) if current.strip() else {}
        return max(verify_documented(carried_documented(current)), verify_legacy(vendored, models))
    documented = {name: build_documented(spec) for name, spec in DOCUMENTED.items()} if args.fetch_documented \
        else carried_documented(current)
    legacy = {name: build_legacy(name, release, models[name]) for name, release in LEGACY.items()} \
        if args.fetch_legacy else carried_legacy(current, models)
    rulesets, partitions = load_rulesets(data)
    fresh = render(build(models, provenance, documented, signed_elsewhere(models, rulesets, partitions), legacy))

    if args.check:
        if strip_source(current) != strip_source(fresh):
            print(f"{args.output} is stale (generated from {provenance}).", file=sys.stderr)
            return 1
        return 0

    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(fresh, encoding="utf-8")
    shown = args.output.relative_to(REPO_ROOT) if args.output.is_relative_to(REPO_ROOT) else args.output
    print(f"wrote {shown} from {provenance}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
