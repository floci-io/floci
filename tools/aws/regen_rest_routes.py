#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/rest-routes.json from botocore's models.

A REST request is authorized by its route: `IamActionRegistry` maps the HTTP method and path to the
IAM action by these routes, and a route they do not map is left unchecked.
This vendors, for each operation of every botocore model that speaks a REST protocol (`model_names`), served by Floci or
not, its HTTP method and request URI exactly as the SDKs send them, plus the access-denied HTTP status of each model
that declares the error: the status it models, or, for an error botocore gives none, the one Smithy's error trait gives
an error without an httpError trait, 400 for a client error (Sign-In's, whose API reference answers
AccessDeniedException with 400).
A request is the operation whose route it matches, checked as the action
`iam-authorized-actions.json` names for it, or as its own; `IamRestRouteCoverageTest` builds a
request on each route and compares the action the registry gives with that one.

Operations sharing a route are told apart by what botocore models their requests as carrying: the query parameters and
headers of the members their input requires (`requires`: S3's UploadPart, on `PUT /{Bucket}/{Key+}` with PutObject,
requires `partNumber` and `uploadId`, CopyObject the `x-amz-copy-source` header), and a deprecated operation
(`deprecated`) yields to a current one of the same model, route and conditions. An operation whose every request
botocore's endpoint rules send to another service's endpoint, signed for it, is that service's (`signedElsewhere`: S3's
ListDirectoryBuckets, signed `s3express`). Within any scope, the operations of a route must leave every request one
operation: no two current ones requiring the same, and what any two require together required by one of them, the route
requiring all a request carries being its operation (`shared_routes`). The generation fails otherwise, unless one is
left out with why (`NOT_ROUTED`, `notRouted`). Supported shared-controller alternatives are generated beside the modeled
URI, with member-location overrides for the bare route, and its own method where that is not the operation's. These
alternatives describe existing Floci compatibility paths, not additional botocore operations. A route SDKs built on an
older botocore release still send beside the current one is a legacy alternative (`LEGACY`), read from that release's
own model rather than typed by hand: an operation both models hold, on another route than the pinned model gives it, has
the older route vendored as its alternative, checked as the same action. Reading them needs the network, so a
regeneration carries them over from the vendored file, `--fetch-legacy` reads them again, and `--verify` checks the
vendored ones against the release.

The models are botocore's `<model>/<apiVersion>/service-2.json` (Apache-2.0,
https://github.com/boto/botocore), located as `regen_query_services.py` locates them: the latest API version
of each, and every older one botocore ships (`olderVersions`), whose routes an SDK built on it still sends
(Lambda's 2014-11-11 `POST /2014-11-13/event-source-mappings/`, CloudFront's `/2014-05-31/distribution`), each
route checked under its own API version. Each is authorized under the credential scope its own model signs requests for,
read from its metadata. A model that is not read is listed with why (`NOT_READ`, `notRead`).

An endpoint no botocore model describes is read from the AWS page that documents it (`DOCUMENTED`):
the table the page gives each operation, its REST path, IAM action and CloudTrail event, and the
operation's definition in the OpenAPI specification the row links, which gives its method and path;
or the one table a page lists every operation in, each row's route checked against the specification
the page links, under the root its endpoint's format gives, with the members AWS's own checks of the
endpoint send in its paths and queries. Nothing in it is typed by hand. Reading the page needs the
network, so a regeneration carries those routes over from the vendored file, `--fetch-documented` reads
them again, and `--verify` checks the vendored ones against the page.

An endpoint whose page gives its routes as a list, each authorized as the action a sentence of the page names for it,
is read from the file a fetcher vendors from the page (`ROUTED`), on every regeneration: each route the page authorizes
is an operation named after its action, under the credential scope of the botocore model serving the endpoint prefix of
the page's base URL. A route it authorizes as no action is left out. Each route locates the members it carries, each
label of its path by the label's name, and the header the page says names the request's project, where it says one does,
by the header's name. The routes the page gives one shared action, one for each type it acts on (Claude Managed Agents'
tag routes, `POST /agents/{id}/tags` and the memory stores' and sessions'), are one operation, its first route the
operation's and the others its alternatives, each locating its labels by the segment before each and the label's name
(`agents_id`), so that what reads a request's resources tells the routes apart.

An endpoint whose APIs the pages documenting them give one to a page, each authorized as the action the Service
Authorization Reference links to its page, is read the same way, from the file its fetcher vendors (`ROUTED`): an API's
routes are one operation named after its action, its first route the operation's and the others its alternatives, each
locating its labels by their names, as all of an API's routes are on the same resource. The Prometheus-compatible APIs
of Amazon Managed Service for Prometheus are served on a workspace's endpoint, aps-workspaces, which no botocore model
serves; they are read under the credential scope of the one model signing for the name the page's examples sign their
requests with, aps, the amp model's. An API whose page the reference links to no action is authorized as what AWS
documents of it where the reference's link lands on no page (`MEASURED_ROUTED`), and one nothing authorizes fails the
generation, so no route of the endpoint is left unchecked.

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
import html
import json
import re
import sys
from datetime import date
from html.parser import HTMLParser
from pathlib import Path

import fetch_aps_prometheus_routes
import fetch_bedrock_managed_agents_routes
import fetch_bedrock_responses_routes
import fetch_glue_catalog_arns
import fetch_glue_iceberg_rest_translations
import fetch_s3tables_iceberg_rest_members
import fetch_s3tables_iceberg_rest_translations
import vendored_sources
from regen_partitions import resolve_botocore_data, strip_source
from regen_query_services import VERSION_MARK, client_of, latest_model_dir, load_model, versioned_models

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/rest-routes.json"

REST_PROTOCOLS = {"rest-json", "rest-xml"}

# The REST models whose routes are not read, each with why. `regen_iam_authorized_actions` fails for a routed model whose
# credential scope AWS's Service Reference has no namespace for, so one botocore adds is found.
NOT_READ: dict[str, str] = {
    "applicationcostprofiler": "AWS's Service Reference has no namespace for application-cost-profiler, the name its "
                               "requests are signed for, so there is no action to check its routes as",
}
# The operations a model has whose route is left out, each with why: a request on it cannot be told from another
# operation's of its scope.
NOT_ROUTED: dict[str, dict[str, str]] = {
    "bedrock-agent-runtime": {
        "InvokeInlineAgent": "its POST /agents/{sessionId} is bedrock-agent's PrepareAgent, POST /agents/{agentId}/, but "
                             "for a trailing slash; AWS serves each on an endpoint of its own, and a request to Floci "
                             "names neither",
    },
    "lex-models": {
        "GetImport": "its GET /imports/{importId} is Lex V2's DescribeImport but for a trailing slash; AWS serves each "
                     "on an endpoint of its own, and a request to Floci names neither",
        "StartImport": "its POST /imports/ is Lex V2's ListImports; AWS serves each on an endpoint of its own, and a "
                       "request to Floci names neither",
    },
}


@functools.cache
def model_names(data: Path) -> tuple[str, ...]:
    """The botocore models whose REST routes are read: every one in `data` whose latest API version speaks a REST
    protocol but those `NOT_READ` names, whether Floci serves it or not, so a service Floci adds finds its routes
    already here. Each is authorized under the credential scope its own model signs requests for (`credential_scope`):
    Payment Cryptography's data plane signs for `payment-cryptography`, one scope for both of its planes, and OpenSearch
    Service's `opensearch` model for `es`. A scope that is no namespace is read under the one
    iam-authorized-actions.json gives it (`scopeNamespaces`): the IoT data plane's `iot-data` signs `iotdata`, read as
    `iot`, and the Jobs data plane's `iot-jobs-data` as `iotjobsdata`."""
    return tuple(sorted(directory.name for directory in data.iterdir()
                        if directory.name not in NOT_READ and directory.is_dir() and any(directory.glob("*/service-2.json*"))
                        and load_model(latest_model_dir(data, directory.name))["metadata"].get("protocol")
                        in REST_PROTOCOLS))


def routed_models(path: Path = OUTPUT) -> frozenset[str]:
    """The botocore models whose routes are vendored, from the vendored file: not the endpoints AWS documents on pages
    of their own."""
    models = json.loads(path.read_text(encoding="utf-8"))["models"]
    return frozenset(name for name, model in models.items() if "documented" not in model)


def credential_scope(model: dict) -> str:
    """The credential scope a model's requests are signed for: its `signingName`, or its `endpointPrefix` where it
    gives none, as botocore signs them."""
    metadata = model["metadata"]
    return metadata.get("signingName") or metadata["endpointPrefix"]


@functools.cache
def scopes(data: Path) -> dict[str, str]:
    """Each model whose REST routes are read, with the credential scope it is authorized under."""
    return {name: credential_scope(load_model(latest_model_dir(data, name))) for name in model_names(data)}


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
# endpoint is authorized under the one namespace its rows' IAM actions share. Its requests carry the members of their
# Glue operation Apache Iceberg's Glue catalog gives the namespace or the table it acts on (`translations`, the file
# tools/aws/fetch_glue_iceberg_rest_translations.py vendors): each route locates such a member at the label of its path
# Apache Iceberg's REST reference server reads that part from, or at the property of its body a handler does
# (`body.` and the property), where its definition's path or body has it; botocore's Glue model has to take the member
# the catalog's AWS SDK builder names, its name with its first letter in upper case.
#
# A page that lists its operations in one table (`columns`, each read by its heading) gives each row's REST path and
# the IAM actions it needs, and links the OpenAPI specification its endpoint implements rather than each operation's
# definition: each row's method and path have to be a route the linked specification defines, taken under the root
# the page's format of the endpoint gives. A row is the operation of its first IAM action, which has to be its first
# CloudTrail event too, and every request of it needs each action after it as well (`companions`), on resources of the
# types AWS's Service Reference gives that action, which Floci checks it on the resources of those types the operation
# acts on or else creates. Amazon S3 Tables'
# Iceberg REST endpoint is one. Its requests carry the members of their S3 Tables operation where AWS's own checks of
# the endpoint send them (`members`, the file tools/aws/fetch_s3tables_iceberg_rest_members.py vendors): a label of a
# path where a check sends in it a value it also passes as one S3 Tables member, on each route whose label is the same
# parameter of the specification, and a query parameter on its own route alone. A value a check sends in a request body
# gives each position of every route's body that is the same schema component and property (`inBody`), which nothing
# reads yet: a commit names its table as a `TableIdentifier`, which a rename holds twice, as `source` and
# `destination`. Where a body names a table more than once, the member each position is comes from the translations
# of its operation into S3 Tables' (`translations`, the file tools/aws/fetch_s3tables_iceberg_rest_translations.py
# vendors): its route locates each such member at its position, `body.` and the position's path, and its body carries
# no other member there.
#
# An endpoint whose routes name the catalog they act on (`catalogIds`, the file tools/aws/fetch_glue_catalog_arns.py
# vendors) locates the member of its operations' requests the AWS CLI's commands pass a catalog ID to
# (`catalog_id_members`) at the label of its routes the page on the endpoint's catalog path parameter puts its example
# catalogs at, and says how that label spells a catalog ID (`catalog_id_spelling`): the prefix of a request naming none,
# and the character each separator of a catalog path is spelt with.
DOCUMENTED: dict[str, dict] = {
    "glue-iceberg-rest": {
        "page": "https://docs.aws.amazon.com/glue/latest/dg/iceberg-rest-apis.html",
        "type": "Iceberg REST Catalog API",
        "translations": fetch_glue_iceberg_rest_translations.OUTPUT,
        "catalogIds": fetch_glue_catalog_arns.OUTPUT,
    },
    "s3tables-iceberg-rest": {
        "page": "https://docs.aws.amazon.com/AmazonS3/latest/userguide/s3-tables-integrating-open-source.html",
        "columns": {"operation": "Iceberg REST operation", "path": "REST path", "actions": "S3 Tables IAM action",
                    "events": "CloudTrail EventName"},
        "members": fetch_s3tables_iceberg_rest_members.OUTPUT,
        "translations": fetch_s3tables_iceberg_rest_translations.OUTPUT,
    },
}

# An endpoint whose routes a fetcher vendors from the page documenting them, each with the action a sentence of the
# page authorizes it as, by the file it vendors: the Responses API Amazon Bedrock serves on its bedrock-runtime
# endpoint, whose page lists the routes under a base URL and authorizes its stored-response routes as
# "bedrock:GetInvoke, bedrock:CancelInvoke, and bedrock:DeleteInvoke respectively, each on the project"; and the Claude
# Managed Agents API it serves on its bedrock endpoint, whose operations table its fetcher pairs with the actions the
# Service Authorization Reference names "bedrock:VerbAnthropicNoun", and its tag rows with the shared tagging actions
# the user guide's security page gives their routes; and the Prometheus-compatible APIs Amazon Managed Service for
# Prometheus serves on a workspace's aps-workspaces endpoint, each of whose user guide pages the reference links to its
# action.
ROUTED: dict[str, Path] = {
    "aps-prometheus": fetch_aps_prometheus_routes.OUTPUT,
    "bedrock-anthropic": fetch_bedrock_managed_agents_routes.OUTPUT,
    "bedrock-runtime-openai": fetch_bedrock_responses_routes.OUTPUT,
}

# ---------------------------------------------------------------------------------------------------------------------
# What AWS documents of an API of an endpoint `ROUTED` reads whose page the Service Authorization Reference links to no
# action, the reference linking the action it names to a page the guide does not have: by the endpoint and the API's
# page, the action and the evidence, quoted with its links. An entry is refused without a link, for a page the vendored
# file does not leave unlinked (the reference's link has landed on it, or the API is gone), or for an action the file
# does not give a link landing on no API's page.
# ---------------------------------------------------------------------------------------------------------------------
_AMP_GUIDE = "https://docs.aws.amazon.com/prometheus/latest/userguide/"
_AMP_ACTIONS_TABLE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_amp.html"
MEASURED_ROUTED: dict[tuple[str, str], tuple[str, str]] = {
    ("aps-prometheus", _AMP_GUIDE + "AMP-APIReference-DeleteSilence.html"): (
        "aps:DeleteAlertManagerSilence",
        f"the Amazon Managed Service for Prometheus User Guide lists DeleteAlertManagerSilence among its "
        f"Prometheus-compatible APIs ({_AMP_GUIDE}AMP-APIReference-Prometheus-Compatible-Apis.html) and documents it "
        f"on {_AMP_GUIDE}AMP-APIReference-DeleteSilence.html, headed DeleteAlertManagerSilence: 'The DeleteSilence "
        f"deletes one alert silence', 'Valid HTTP verbs: DELETE', 'Valid URIs: "
        f"/workspaces/workspaceId/alertmanager/api/v2/silence/silenceID'; the Service Authorization Reference's "
        f"actions table ({_AMP_ACTIONS_TABLE}) gives aps:DeleteAlertManagerSilence 'Grants permission to delete a "
        f"silence' on workspace* and links it to {_AMP_GUIDE}AMP-APIReference-DeleteAlertManagerSilence.html, a page "
        f"the guide does not have, which AWS answers with the guide's first page; and the guide's Grafana alerting "
        f"page ({_AMP_GUIDE}integrating-grafana.html) lists aps:DeleteAlertManagerSilence, beside "
        f"aps:ListAlertManagerSilences and aps:PutAlertManagerSilences, among the permissions 'Amazon Managed "
        f"Grafana must have ... for your Prometheus resources'"),
    ("aps-prometheus", _AMP_GUIDE + "anomaly-detection-api.html"): (
        "aps:PreviewAnomalyDetector",
        f"the Amazon Managed Service for Prometheus User Guide documents PreviewAnomalyDetector on "
        f"{_AMP_GUIDE}anomaly-detection-api.html, headed 'PreviewAnomalyDetector API': 'Use the "
        f"PreviewAnomalyDetector operation to create an endpoint that demonstrates how your metric data will be "
        f"analyzed by the anomaly detection algorithm', 'Valid HTTP verbs GET, POST', its sample request 'POST "
        f"/workspaces/workspace-id/anomalydetectors/preview', and its anomaly detection page "
        f"({_AMP_GUIDE}prometheus-anomaly-detection.html) says 'see PreviewAnomalyDetector API'; the Service "
        f"Authorization Reference's actions table ({_AMP_ACTIONS_TABLE}) gives aps:PreviewAnomalyDetector 'Grants "
        f"permission to preview anomaly detection on AMP workspace metrics' on workspace* and links it to "
        f"{_AMP_GUIDE}AMP-APIReference-PreviewAnomalyDetector.html, a page the guide does not have, which AWS answers "
        f"with the guide's first page"),
}
# A label of a documented route's path, by its name.
ROUTED_LABEL_RE = re.compile(r"\{(?P<name>[A-Za-z][A-Za-z0-9_]*)\}")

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
# A parameter every operation of a path takes, named by its entry among the specification's parameters.
DEFINITION_PATH_PARAMETER = re.compile(r"^      - \$ref:\s*'#/components/parameters/([A-Za-z0-9_.-]+)'\s*$")
# The format a page gives its endpoint's URL in, and a link to the OpenAPI specification the endpoint implements.
ENDPOINT_FORMAT = re.compile(r"<p>[^<]*\bendpoints have the following format:\s*</p>\s*<pre[^>]*>.*?"
                             r"<code[^>]*>(?P<url>[^<]+)</code>", re.S)
SPECIFICATION_LINK = re.compile(r'<a href="https://github\.com/(?P<owner>[^/"]+)/(?P<repo>[^/"]+)/blob/'
                                r'(?P<ref>[^/"]+)/(?P<path>[^"#]+\.yaml)"[^>]*>\s*<span>[^<]*\bOpen API '
                                r'specification</span>')
PAGE_ROUTE = re.compile(r"^([A-Z]+)\s*(/\S*)$")
# The Service Reference document of a namespace, which gives each of its actions the resource types it acts on.
SERVICE_REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/{0}/{0}.json"
DEFINITION_KEY = re.compile(r"^(\s*)(?:'([^']*)'|\"([^\"]*)\"|([^\s:'\"-][^:]*)):\s*(\S.*)?$")
DEFINITION_REF = re.compile(r"^\s*\$ref:\s*'#/components/(responses|schemas)/([A-Za-z0-9_.-]+)'\s*$")
DEFINITION_ITEM = re.compile(r"^\s*-\s*(\S+)\s*$")
# An Apache Iceberg REST catalog error, the specification's ErrorModel, names these members, the ones a refusal fills.
ERROR_MODEL_MEMBERS = ("message", "type", "code")
ACCESS_DENIED_CODES = ("AccessDenied", "AccessDeniedException", "AuthorizationError")


def access_denied_error(model: dict) -> dict | None:
    """The code and HTTP status of the access denied error the model's operations declare, or None when they declare
    none. The status is the one it models or, for an exception botocore models none for, Smithy's default for an error
    without an httpError trait, 500 for a server error (`fault`) and 400 for a client one."""
    found = set()
    for operation in model["operations"].values():
        for reference in operation.get("errors", []):
            name = reference["shape"]
            shape = model.get("shapes", {}).get(name, {})
            error = shape.get("error", {})
            code = error.get("code", name)
            if code in ACCESS_DENIED_CODES and ("httpStatusCode" in error or shape.get("exception")):
                status = error.get("httpStatusCode", 500 if shape.get("fault") else 400)
                if type(status) is not int or not 400 <= status <= 599:
                    raise SystemExit(f"error: invalid access-denied HTTP status {status!r}")
                found.add((code, status))
    if len(found) > 1:
        raise SystemExit("error: a model declares several access denied errors: "
                         + ", ".join(f"{code} {status}" for code, status in sorted(found)))
    if not found:
        return None
    code, status = next(iter(found))
    return {"code": code, "status": status}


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


def definition_children(lines: list[str], start: int, end: int) -> dict[str, int]:
    """Each key of the shallowest indent in lines `start` to `end` of a definition, with its first line."""
    keyed = [index for index in range(start, end) if content(lines[index])]
    if not keyed:
        return {}
    depth = min(indent_of(lines[index]) for index in keyed)
    found: dict[str, int] = {}
    for index in keyed:
        match = DEFINITION_KEY.match(lines[index])
        if indent_of(lines[index]) == depth and match is not None:
            found.setdefault(next(group for group in match.groups()[1:4] if group is not None), index)
    return found


def definition_child(lines: list[str], start: int, end: int, key: str) -> int | None:
    """The line of `key` among the keys of the shallowest indent in lines `start` to `end` of a definition."""
    return definition_children(lines, start, end).get(key)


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


def forbidden_response(lines: list[str], operation_line: int | None, link: str) -> str:
    """The response component the operation whose method key is on the line answers a 403 with."""
    status = definition_path(lines, operation_line, "responses", "403") if operation_line is not None else None
    name = definition_ref(lines, status, "responses")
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


def own_ref(lines: list[str], index: int | None) -> str | None:
    """The schema component the key on line `index` is, by a `$ref` among its own keys; None for one it defines in
    place."""
    if index is None:
        return None
    ref = definition_child(lines, index + 1, block_end(lines, index), "$ref")
    match = DEFINITION_REF.match(lines[ref]) if ref is not None else None
    return match.group(2) if match is not None and match.group(1) == "schemas" else None


def body_schema(lines: list[str], route: tuple[str, str]) -> str | None:
    """The schema component a route's operation takes its JSON request body as; None for one taking no body."""
    method, path = route
    return own_ref(lines, definition_path(lines, -1, "paths", path, method.lower(), "requestBody", "content",
                                          "application/json", "schema"))


def body_entry(lines: list[str], schema: str, path: str, where: str) -> tuple[str, str]:
    """Where a value at the dotted `path` of a body of `schema` sits: the last schema component the path's properties
    lead to by their `$ref`, and the property of it the value is, empty for the component itself."""
    component, rest = schema, ""
    for key in path.split("."):
        index = None if rest else definition_path(lines, -1, "components", "schemas", component, "properties", key)
        if index is None:
            raise SystemExit(f"error: {where} sends {path}, which the schema {schema} does not define")
        ref = own_ref(lines, index)
        component, rest = (ref, "") if ref is not None else (component, key)
    return component, rest


def body_positions(lines: list[str], schema: str, path: str = "",
                   seen: frozenset[str] = frozenset()) -> list[tuple[str, tuple[str, str]]]:
    """Each property a body of `schema` holds, by its dotted path, with where it sits as `body_entry` gives it, through
    each property whose `$ref` makes it a schema component of its own."""
    properties = definition_path(lines, -1, "components", "schemas", schema, "properties")
    if properties is None or schema in seen:
        return []
    found = []
    for key, index in definition_children(lines, properties + 1, block_end(lines, properties)).items():
        at = f"{path}.{key}" if path else key
        ref = own_ref(lines, index)
        found.append((at, (ref, "") if ref is not None else (schema, key)))
        if ref is not None:
            found.extend(body_positions(lines, ref, at, seen | {schema}))
    return found


def definition_items(lines: list[str], index: int | None) -> list[str]:
    """The items of the list under the key on line `index`."""
    if index is None:
        return []
    return [match.group(1) for match in (DEFINITION_ITEM.match(line) for line in lines[index + 1:block_end(lines, index)])
            if match is not None]


def defined_routes(definition: str) -> dict[tuple[str, str], dict]:
    """The method and path of every operation an OpenAPI definition defines, each with the query parameters it declares
    in place (`query`) and each label of its path that names an entry of the specification's parameters every
    operation of the path takes (`labels`, the label's name to the entry's)."""
    lines = definition.split("\n")
    routes: dict[tuple[str, str], dict] = {}
    shared: dict[str, dict[str, str]] = {}
    path = route = parameter = None
    for line in lines:
        defined = DEFINITION_PATH.match(line)
        if defined is not None:
            path, route, parameter = defined.group(1), None, None
            shared[path] = {}
            continue
        method = DEFINITION_METHOD.match(line)
        if method is not None and path is not None:
            route, parameter = (method.group(1).upper(), path), None
            routes[route] = {"query": set(), "labels": shared[path]}
            continue
        entry = DEFINITION_PATH_PARAMETER.match(line)
        if entry is not None and path is not None and route is None:
            name = parameter_name(lines, entry.group(1))
            if name is not None and "{" + name + "}" in path:
                shared[path][name] = entry.group(1)
            continue
        named = DEFINITION_PARAMETER.match(line)
        if named is not None:
            parameter = named.group(1)
        elif route is not None and parameter is not None and DEFINITION_IN_QUERY.match(line):
            routes[route]["query"].add(parameter)
    return routes


def parameter_name(lines: list[str], entry: str) -> str | None:
    """The name the specification's parameters entry `entry` gives the parameter it declares."""
    index = definition_path(lines, -1, "components", "parameters", entry, "name")
    match = DEFINITION_KEY.match(lines[index]) if index is not None else None
    return match.group(5).strip("'\"") if match is not None and match.group(5) else None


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
    return vendored_sources.fetch_bytes(url, agent="floci-aws-data-generator")


def fetch_url(url: str) -> str:
    return fetch_bytes(url).decode("utf-8")


def build_documented(spec: dict, fetch=fetch_url, inputs=None) -> dict:
    """The routes of a documented endpoint, read from its page and the definitions its rows link: one per Glue
    operation, its first row in the page's order the route and the others its alternatives, with their method where
    it is not the route's. Where the page's REST path differs from the definition its row links, the definition's
    method and path are taken and the difference recorded. The endpoint is authorized under the namespace its rows' IAM
    actions share. A page that lists its operations in one table is read by `build_tabulated`."""
    if "columns" in spec:
        return build_tabulated(spec, fetch, inputs)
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
    translations = json.loads(Path(spec["translations"]).read_text(encoding="utf-8"))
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
        response = forbidden_response(definitions[raw].split("\n"), line - 1, row["Open API definition"])
        if response not in refusals:
            refusals[response] = access_denied(definitions[raw], response, row["Open API definition"])
        page_method, route, prefix, differs = documented_route(row.get("REST path", ""), defined)
        if prefix is not None:
            prefixes.add("/".join(prefix))
        if differs or page_method != method:
            differences.append(f"{name}: the page gives {row['REST path']}, its definition {method} {defined}")
        operation = action.split(":", 1)[1]
        located = catalog_located(translations, definitions[raw].split("\n"), (method, defined), route, operation,
                                  inputs(scope, operation) if inputs is not None else set(),
                                  f"{name} on {spec['page']}")
        if operation not in operations:
            operations[operation] = {"method": method, "requestUri": route}
            if located:
                operations[operation]["located"] = located
        else:
            # An alternative says where it locates the members its path no longer holds.
            alternative = {"requestUri": route, "located": located} if method == operations[operation]["method"] \
                else {"method": method, "requestUri": route, "located": located}
            operations[operation].setdefault("alternatives", []).append(alternative)
    if len(prefixes) > 1 or len(refs) > 1:
        raise SystemExit(f"error: {spec['page']} gives its routes more than one prefix {sorted(prefixes)} or "
                         f"definition {sorted(refs)}")
    if len(refusals) != 1:
        raise SystemExit(f"error: {spec['page']} links operations answering a 403 with more than one response "
                         f"{sorted(refusals)}")
    documented = {"page": spec["page"], "definitions": sorted(definitions), "pageDiffers": differences,
                  "accessDenied": next(iter(refusals.values())),
                  "translations": Path(spec["translations"]).relative_to(REPO_ROOT).as_posix()}
    if "catalogIds" in spec:
        source = json.loads(Path(spec["catalogIds"]).read_text(encoding="utf-8"))
        label, spelling = catalog_id_spelling(source, operations, spec["catalogIds"])
        named = set(catalog_id_members(source, operations,
                                       lambda operation: inputs(scope, operation) if inputs is not None else set(),
                                       spec["catalogIds"]).values())
        if len(named) != 1:
            raise SystemExit(f"error: {spec['catalogIds']} passes a catalog ID to more than one member {sorted(named)}")
        located_catalog(operations, label, named.pop(),
                        lambda operation: inputs(scope, operation) if inputs is not None else set())
        documented["catalogIds"] = Path(spec["catalogIds"]).relative_to(REPO_ROOT).as_posix()
        documented["spelled"] = {label: spelling}
    return {
        "credentialScope": scope,
        "apiVersion": next(iter(refs)),
        "documented": {**documented, "retrieved": date.today().isoformat()},
        "operations": dict(sorted(operations.items())),
    }


# A catalog ID as the page on the endpoint's catalog path parameter styles one: words, each a catalog's name or an
# account, between colons and slashes (`accountId:catalog1/catalog2`). A row styling none is the prefix of a request
# naming no catalog ID (`not required`).
CATALOG_ID_STYLE_RE = re.compile(r"[A-Za-z0-9-]+(?:[:/][A-Za-z0-9-]+)*")
CATALOG_ID_SEPARATOR_RE = re.compile(r"[:/]")
# An account's id, as the page's example catalog IDs give one where its style names the account.
ACCOUNT_ID_RE = re.compile(r"\d{12}")


def catalog_id_parameters(source: dict, where: str) -> list[tuple[str, str]]:
    """Each AWS CLI command of the source that passes a catalog ID, with the one parameter it passes it to: the one
    whose value is styled as a catalog ID naming nested catalogs is (`accountId:catalog1/catalog2`), its words between
    the same separators in the same order. A command passing it to more than one parameter, or a source with no command
    passing one, is refused."""
    styles = {tuple(CATALOG_ID_SEPARATOR_RE.findall(row["catalogId"])) for row in source["catalogIds"]
              if CATALOG_ID_STYLE_RE.fullmatch(row["catalogId"]) and CATALOG_ID_SEPARATOR_RE.search(row["catalogId"])}
    found = []
    for command in source["commands"]:
        passed = [name for name, value in command["parameters"].items() if CATALOG_ID_STYLE_RE.fullmatch(value)
                  and tuple(CATALOG_ID_SEPARATOR_RE.findall(value)) in styles]
        if len(passed) > 1:
            raise SystemExit(f"error: {where} gives the command {command['command']} a catalog ID in each of {passed}")
        found += [(command["command"], parameter) for parameter in passed]
    if not found:
        raise SystemExit(f"error: {where} gives no AWS CLI command passing a catalog ID styled as its rows style one")
    return found


def cli_named(written: str, names) -> str | None:
    """The one of botocore's `names` an AWS CLI name is (`create-table`, `--catalog-id`): the one whose name in lower
    case is the CLI's without its hyphens; none when no one is."""
    found = [name for name in names if name.lower() == written.lstrip("-").replace("-", "").lower()]
    return found[0] if len(found) == 1 else None


def catalog_id_members(source: dict, operations, members, where: str) -> dict[str, str]:
    """The member of botocore's request of each of `operations` that an AWS CLI command of the source passes a catalog
    ID to (`catalog_id_parameters`), by the operation the command is: the one the CLI names as the command, its member
    the one the CLI names as the parameter, among the request's `members`. A command of none of `operations` is left
    out; one whose parameter is no member is refused, as is a source none of whose commands is one of them."""
    found = {}
    for command, parameter in catalog_id_parameters(source, where):
        operation = cli_named(command, operations)
        if operation is None:
            continue
        member = cli_named(parameter, [name for name in members(operation) if "." not in name])
        if member is None:
            raise SystemExit(f"error: {where} passes a catalog ID to {parameter} of {command}, which botocore's "
                             f"request of {operation} does not take")
        found[operation] = member
    if not found:
        raise SystemExit(f"error: {where} passes a catalog ID with no command of {sorted(operations)}")
    return found


def catalog_id_spelling(source: dict, operations: dict[str, dict], where: str) -> tuple[str, dict]:
    """The label of the routes the source's example routes give their example catalogs at, and how a request spells a
    catalog ID there: `absent`, the prefix of the row styling none, for a request naming none, and `path`, the
    character a route spells each separator between two catalogs' names with, where it differs; the separator after an
    account an ID leads with is no path's. Example routes giving their catalogs at no label of a route, or at more than
    one, a separator spelt two ways or two alike, which no route could be read back from, or no row or more than one
    styling none, are refused."""
    routes = [(alternative.get("method", entry["method"]), alternative["requestUri"])
              for entry in operations.values() for alternative in [entry, *entry.get("alternatives", [])]]
    labels, spelled, absent = set(), {}, []
    for row in source["catalogIds"]:
        method, path = row["exampleRoute"].split(" ", 1)
        example = path.strip("/").split("/")
        at = {(segments[-len(example) + index][1:-1], given)
              for routed, uri in routes if routed == method
              for segments in [uri.strip("/").split("/")] if len(segments) >= len(example)
              for index, given in enumerate(example)
              if segments[-len(example) + index].startswith("{")
              and all(segments[-len(example) + other] == word for other, word in enumerate(example) if other != index)}
        if len({label for label, _ in at}) != 1:
            raise SystemExit(f"error: {where} gives the example route {row['exampleRoute']} its catalog at "
                             f"{sorted(at)}, not at one label of a route")
        label, prefix = at.pop()
        labels.add(label)
        if not CATALOG_ID_STYLE_RE.fullmatch(row["catalogId"]):
            absent.append(prefix)
            continue
        styled = CATALOG_ID_SEPARATOR_RE.findall(row["catalogId"])
        given = CATALOG_ID_SEPARATOR_RE.findall(prefix)
        if len(styled) != len(given):
            raise SystemExit(f"error: {where} spells the catalog ID {row['catalogId']} as {prefix}, another number "
                             f"of catalogs")
        account = ACCOUNT_ID_RE.fullmatch(CATALOG_ID_SEPARATOR_RE.split(prefix)[0]) is not None
        for separator, spelt in list(zip(styled, given))[1 if account else 0:]:
            spelled.setdefault(separator, set()).add(spelt)
    if len(labels) != 1 or len(absent) != 1:
        raise SystemExit(f"error: {where} gives its example catalogs at the labels {sorted(labels)}, and {absent} as "
                         f"a request naming none")
    if any(len(spelt) != 1 for spelt in spelled.values()) \
            or len({spelt for each in spelled.values() for spelt in each}) != len(spelled):
        raise SystemExit(f"error: {where} spells a separator of a catalog's path two ways, or two alike: {spelled}")
    path = {separator: spelt for separator, (spelt,) in sorted(spelled.items()) if spelt != separator}
    return labels.pop(), {"absent": absent[0], "path": path}


def located_catalog(operations: dict[str, dict], label: str, member: str, members) -> None:
    """Locates `member` at `label` on each route of `operations` whose path has that label and whose operation's
    request botocore gives that member, in place, its members after its path and before its alternatives."""
    for operation, entry in operations.items():
        if member not in members(operation):
            continue
        for route in [entry, *entry.get("alternatives", [])]:
            if "{" + label + "}" in route["requestUri"]:
                located = dict(sorted({**route.get("located", {}), member: "{" + label + "}"}.items()))
                rest = {key: value for key, value in route.items() if key not in ("method", "requestUri", "located")}
                kept = {key: route[key] for key in ("method", "requestUri") if key in route}
                route.clear()
                route.update({**kept, "located": located, **rest})


def catalog_located(translations: dict, lines: list[str], route: tuple[str, str], uri: str, operation: str,
                    members: set[str], where: str) -> dict[str, str]:
    """Where a route of a Glue operation, its definition's `route` served at `uri`, names each member of the
    operation's request (`members`) the translations give the namespace or the table: the label of its path the
    reference server reads that part from, or the property of its body a handler reads it from (`body.` and the
    property); none for a member whose part the route names nowhere. A translated member botocore does not take, or a
    part the route names twice, is refused."""
    located = {}
    schema = body_schema(lines, route)
    for written, given in translations["requests"].get(operation, {}).items():
        member = botocore_member(written, members, f"{where}: {operation}")
        positions = ["{" + label + "}" for label, read in translations["labels"].items()
                     if read["part"] == given["part"] and "{" + label + "}" in uri]
        for name, read in translations["bodies"].get(schema, {}).items() if schema is not None else []:
            if read["part"] == given["part"]:
                body_entry(lines, schema, name, where)
                positions.append("body." + name)
        if len(positions) > 1:
            raise SystemExit(f"error: {where} names the {given['part']} {operation}'s {member} is at {positions}")
        if positions:
            located[member] = positions[0]
    return dict(sorted(located.items()))


def botocore_member(written: str, members: set[str], where: str) -> str:
    """The member of botocore's request an AWS SDK builder's dotted `written` name is: the one whose each step is the
    builder's with its first letter in upper case."""
    step = written.split(".")
    found = [member for member in members if [part[:1].lower() + part[1:] for part in member.split(".")] == step]
    if len(found) != 1:
        raise SystemExit(f"error: {where} is given {written}, which botocore's request does not take")
    return found[0]


def build_tabulated(spec: dict, fetch=fetch_url, inputs=None) -> dict:
    """The routes of a documented endpoint whose page lists its operations in one table, authorized under the namespace
    its rows' IAM actions share: one per operation of a row's first IAM action, its first row in the page's order the
    route and the others its alternatives, each under the root the page's format of the endpoint gives at the path the
    page gives, which the specification the page links has to define for the method the page gives. Each says where it
    locates the members of its operation AWS's checks of the endpoint send (`located_members`), and where its body
    carries them (`body_members`), where `inputs` gives the operation's request those members, and which IAM actions
    every request of it needs besides (`companions`)."""
    columns = spec["columns"]
    page = fetch(spec["page"])
    rows = column_rows(page, list(columns.values()))
    if not rows:
        raise SystemExit(f"error: {spec['page']} lists no operation under the headings {sorted(columns.values())}")
    namespaces = {action.strip().split(":", 1)[0] for row in rows for action in row[columns["actions"]].split(",")}
    if len(namespaces) != 1:
        raise SystemExit(f"error: {spec['page']} gives its operations IAM actions of more than one namespace "
                         f"{sorted(namespaces)}")
    scope = namespaces.pop()
    root = endpoint_root(page, spec["page"])
    definition, ref = specification(page, spec["page"])
    text = fetch(definition)
    defined, lines = defined_routes(text), text.split("\n")
    evidence = json.loads(Path(spec["members"]).read_text(encoding="utf-8"))
    if evidence.get("root") != root:
        raise SystemExit(f"error: {spec['page']} gives its endpoint the root {root}, and the checks of "
                         f"{spec['members']} send under {evidence.get('root')}")
    carried, queried, bodied = evidence_members(evidence, defined, lines, spec["members"])
    translations = {translation["operation"]: translation for translation in
                    json.loads(Path(spec["translations"]).read_text(encoding="utf-8"))["translations"]}
    url = SERVICE_REFERENCE.format(scope)
    reference = json.loads(fetch(url))
    operations: dict[str, dict] = {}
    refusals = set()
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
                             f"{definition} defines")
        method, path = match.groups()
        operation_line = definition_path(lines, -1, "paths", path, method.lower())
        refusals.add(forbidden_response(lines, operation_line, f"{method} {path} in {definition}"))
        operation = actions[0].split(":", 1)[1]
        members = inputs(scope, operation) if inputs is not None else set()
        route = {"requestUri": root + path,
                 "located": located_members((method, path), defined[(method, path)], carried, queried, members)}
        in_body = body_members((method, path), lines, bodied, members)
        if name in translations:
            translated(translations.pop(name), (method, path), operation, lines, members, route, in_body)
        if in_body:
            route["inBody"] = in_body
        if len(actions) > 1:
            route["companions"] = [{"action": action, "types": action_types(reference, action, url)}
                                   for action in actions[1:]]
        if operation not in operations:
            operations[operation] = {"method": method, **route}
        elif method == operations[operation]["method"]:
            operations[operation].setdefault("alternatives", []).append(route)
        else:
            operations[operation].setdefault("alternatives", []).append({"method": method, **route})
    if translations:
        raise SystemExit(f"error: {spec['translations']} translates {sorted(translations)}, which "
                         f"{spec['page']} lists no route of")
    if len(refusals) != 1:
        raise SystemExit(f"error: {spec['page']} lists operations answering a 403 with more than one response "
                         f"{sorted(refusals)}")
    response, = refusals
    return {
        "credentialScope": scope,
        "apiVersion": ref,
        "documented": {"page": spec["page"], "definitions": [definition], "reference": url,
                       "members": Path(spec["members"]).relative_to(REPO_ROOT).as_posix(),
                       "translations": Path(spec["translations"]).relative_to(REPO_ROOT).as_posix(),
                       "accessDenied": access_denied(text, response, definition),
                       "retrieved": date.today().isoformat()},
        "operations": dict(sorted(operations.items())),
    }


def translated(translation: dict, route: tuple[str, str], operation: str, lines: list[str], members: set[str],
               located: dict, in_body: dict[str, list[str]]) -> None:
    """Locate at its body's position each member a translation of the route's operation gives one (`body.` and the
    position's path), refusing one whose S3 Tables request, body schema, position or member the route's operation, the
    specification and botocore do not bear out; and leave its body carrying no other member at those positions."""
    where = f"the translation of {translation['operation']}"
    if translation["s3tables"] != operation:
        raise SystemExit(f"error: {where} builds {translation['s3tables']}, not {operation}")
    schema = body_schema(lines, route)
    if schema != translation["request"]:
        raise SystemExit(f"error: {where} takes a {translation['request']}, and {route[0]} {route[1]} a body of "
                         f"{schema}")
    for position, given in translation["body"].items():
        body_entry(lines, schema, position, where)
        member = given["member"]
        if member not in members:
            raise SystemExit(f"error: {where} gives {member}, which botocore's {operation} does not take")
        if member in located["located"]:
            raise SystemExit(f"error: {route[0]} {route[1]} carries {member} in {located['located'][member]} and "
                             f"its body's {position}")
        located["located"][member] = "body." + position
    for member in list(in_body):
        in_body[member] = [position for position in in_body[member] if position not in translation["body"]]
        if not in_body[member]:
            del in_body[member]
    located["located"] = dict(sorted(located["located"].items()))


def action_types(reference: dict, action: str, url: str) -> list[str]:
    """The resource types the namespace's Service Reference gives an action, refusing one it lists not or with none:
    an action a route needs besides its operation's is checked on resources of those types."""
    name = action.split(":", 1)[1]
    listed = [sorted(resource["Name"] for resource in entry.get("Resources") or [])
              for entry in reference.get("Actions", []) if entry.get("Name") == name]
    if len(listed) != 1 or not listed[0]:
        raise SystemExit(f"error: {url} gives {action} no resource type")
    return listed[0]


def endpoint_root(page: str, url: str) -> str:
    """The path of the endpoint's URL in the format the page gives it ("endpoints have the following format:")."""
    found = {re.sub(r"^https://[^/]+", "", html.unescape(match.group("url")).strip())
             for match in ENDPOINT_FORMAT.finditer(page)}
    if len(found) != 1 or not next(iter(found)).startswith("/"):
        raise SystemExit(f"error: {url} gives its endpoint no one format with a path: {sorted(found)}")
    return found.pop()


def specification(page: str, url: str) -> tuple[str, str]:
    """The raw file of the OpenAPI specification the page links its endpoint as implementing, and the ref it links."""
    links = {(match.group("owner"), match.group("repo"), match.group("ref"), match.group("path"))
             for match in SPECIFICATION_LINK.finditer(page)}
    if len(links) != 1:
        raise SystemExit(f"error: {url} links no one Open API specification: {sorted(links)}")
    owner, repo, ref, path = links.pop()
    return f"https://raw.githubusercontent.com/{owner}/{repo}/{ref}/{path}", ref


def evidence_route(method: str, path: str, defined: dict[tuple[str, str], dict]) -> tuple[tuple[str, str], dict]:
    """The route of the specification a check's request takes, and the label of it each value the check puts in its
    path sits in: the route of the request's method whose segments the request's match, a literal one alike and a
    value or a literal in a label."""
    sent = path.strip("/").split("/")
    taken = []
    for route in defined:
        segments = route[1].strip("/").split("/")
        if route[0] != method or len(segments) != len(sent):
            continue
        labels = {}
        for ours, theirs in zip(sent, segments):
            label = re.fullmatch(r"\{([^{}]+)}", theirs)
            value = re.fullmatch(r"\{([^{}]+)}", ours)
            if label is not None:
                if value is not None:
                    labels[value.group(1)] = label.group(1)
            elif value is not None or ours != theirs:
                break
        else:
            taken.append((route, labels))
    if len(taken) != 1:
        raise SystemExit(f"error: a check's {method} {path} takes {len(taken)} routes of the specification, not one")
    return taken[0]


def evidence_members(evidence: dict, defined: dict[tuple[str, str], dict], lines: list[str],
                     source) -> tuple[dict, dict, dict]:
    """The S3 Tables member AWS's checks of the endpoint pass each value they send as: by the specification's
    parameters entry of the label a value sits in, by the route and name of a query parameter, and by the schema
    component and property a value of a body sits in (`body_entry`). A value passed as no member says nothing; one
    entry, query parameter or property passed as two members fails the generation."""
    carried: dict[str, set[str]] = {}
    queried: dict[tuple[str, str, str], set[str]] = {}
    bodied: dict[tuple[str, str], set[str]] = {}
    for request in evidence["requests"]:
        route, labels = evidence_route(request["method"], request["path"], defined)
        for value, sent in request["labels"].items():
            entry = defined[route]["labels"].get(labels.get(value, ""))
            members = {passed["member"] for passed in sent["passedAs"]}
            if entry is not None and members:
                carried.setdefault(entry, set()).update(members)
        for parameter, sent in request["query"].items():
            if parameter not in defined[route]["query"]:
                raise SystemExit(f"error: {request['check']} sends {parameter} to {route[0]} {route[1]}, which "
                                 f"declares no such query parameter")
            members = {passed["member"] for passed in sent["passedAs"]}
            if members:
                queried.setdefault((*route, parameter), set()).update(members)
        schema = body_schema(lines, route) if request.get("body") else None
        for path, sent in request.get("body", {}).items():
            if schema is None:
                raise SystemExit(f"error: {request['check']} sends a body to {route[0]} {route[1]}, which takes none")
            members = {passed["member"] for passed in sent["passedAs"]}
            if members:
                bodied.setdefault(body_entry(lines, schema, path, request["check"]), set()).update(members)
    for where, members in (*carried.items(), *queried.items(), *bodied.items()):
        if len(members) != 1:
            raise SystemExit(f"error: the checks of {source} pass the value of {where} as {sorted(members)}, not one "
                             f"member")
    return ({entry: members.pop() for entry, members in carried.items()},
            {where: members.pop() for where, members in queried.items()},
            {entry: members.pop() for entry, members in bodied.items()})


def located_members(route: tuple[str, str], defined: dict, carried: dict[str, str],
                    queried: dict[tuple[str, str, str], str], members: set[str]) -> dict[str, str]:
    """Where a route locates each member of its operation's request (`members`) AWS's checks send: a label of its path
    whose parameters entry a check passes as the member, or a query parameter of its own a check passes so."""
    located = {}
    for label, entry in defined["labels"].items():
        member = carried.get(entry)
        if member in members:
            located[member] = "{" + label + "}"
    for parameter in defined["query"]:
        member = queried.get((*route, parameter))
        if member in members:
            if member in located:
                raise SystemExit(f"error: {route[0]} {route[1]} carries {member} in {located[member]} and "
                                 f"?{parameter}")
            located[member] = "?" + parameter
    return dict(sorted(located.items()))


def body_members(route: tuple[str, str], lines: list[str], bodied: dict[tuple[str, str], str],
                 members: set[str]) -> dict[str, list[str]]:
    """Where a route's body carries each member of its operation's request (`members`) AWS's checks send in a body:
    each position of it that is the schema component and property a check's value passed as the member sits in."""
    schema = body_schema(lines, route)
    found: dict[str, list[str]] = {}
    for at, entry in body_positions(lines, schema) if schema is not None else []:
        member = bodied.get(entry)
        if member in members:
            found.setdefault(member, []).append(at)
    return {member: sorted(paths) for member, paths in sorted(found.items())}


def routed_routes(source: dict) -> list[tuple[str, list[dict]]]:
    """Each action the routes of an endpoint `ROUTED` reads are authorized as, from the file its fetcher vendors
    (`source`), with its routes: an authorized route's own, the routes of a tag row together, and those of an API."""
    authorized = source["authorized"]
    return ([(route["action"], [route]) for route in authorized.get("routes", [])]
            + [(row["action"], row["routes"]) for row in source.get("tags", {}).get("rows", [])]
            + [(api["action"], api["routes"]) for api in authorized.get("apis", [])])


def routed_apart(source: dict, routes: list[dict]) -> bool:
    """Whether the routes of an action are told apart by what they locate: those of a tag row, each on a type of its
    own, are; an API's, all on the same resource, are not."""
    return len(routes) > 1 and any(row["routes"] == routes for row in source.get("tags", {}).get("rows", []))


def routed_located(source: dict, routes: list[dict]) -> list[dict[str, str]]:
    """Where each of an action's routes (`routed_routes`) locates its members: each label of its path by the label's
    name, or, of a tag row's several routes (`routed_apart`), by the segment before it and its name (`agents_id` for
    `/agents/{id}/tags`), so that a member each route gives alone tells them apart; and the header the page says names
    the request's project, if it says one does, by the header's name with each `-` as `_`. A label of a tag row's
    routes no literal segment goes before, or one two of them locate alike, fails the generation."""
    header = source.get("project", {}).get("header")
    apart = routed_apart(source, routes)
    found = []
    for route in routes:
        located = {}
        segments = route["path"].split("/")
        for at, segment in enumerate(segments):
            for label in ROUTED_LABEL_RE.findall(segment):
                if apart and (segment != "{" + label + "}" or not at or not segments[at - 1]
                              or ROUTED_LABEL_RE.search(segments[at - 1])):
                    raise SystemExit(f"error: the label {{{label}}} of {route['method']} {route['path']}, one of "
                                     f"{len(routes)} routes of one action, follows no literal segment")
                located[f"{segments[at - 1]}_{label}" if apart else label] = "{" + label + "}"
        if header:
            located[header.replace("-", "_")] = "^" + header
        found.append(dict(sorted(located.items())))
    labelled = [member for located in found for member, where in located.items() if where.startswith("{")]
    if apart and len(labelled) != len(set(labelled)):
        raise SystemExit(f"error: two of the routes {[route['path'] for route in routes]} of one action locate a "
                         f"label alike")
    return found


def build_routed(source: dict, models: dict[str, dict], where: Path) -> dict:
    """The routes of an endpoint `ROUTED` reads, from the file its fetcher vendors (`source`): one operation named after
    the action each authorized route, or the routes of each tag row or API, are authorized as (`routed_routes`), its
    first route the operation's and the others its alternatives, under the credential scope of the one botocore model
    whose endpoint prefix the page's base URL gives, or, where no model serves that prefix, of the one signing for the
    name the page signs the endpoint's requests with (`signingName`), each locating its members as `routed_located`
    does. An action of another namespace than that scope, an action of two rows, or a route outside the base URL's
    path fail the generation."""
    endpoint = source["endpoint"]
    prefix = endpoint["endpointPrefix"]
    serving = sorted(name for name, model in models.items()
                     if name == client_of(name) and model["metadata"].get("endpointPrefix") == prefix)
    signing = endpoint.get("signingName")
    if not serving and signing:
        serving = sorted(name for name, model in models.items()
                         if name == client_of(name) and credential_scope(model) == signing)
    if len(serving) != 1:
        signed = f" signed for {signing!r}" if signing else ""
        raise SystemExit(f"error: {where} gives the endpoint prefix {prefix!r}{signed}, which botocore "
                         f"models {serving} serve, not one")
    scope = credential_scope(models[serving[0]])
    operations: dict[str, dict] = {}
    for action, routes in routed_routes(source):
        namespace, operation = action.split(":", 1)
        for route in routes:
            if namespace != scope or operation in operations or not route["path"].startswith(endpoint["path"] + "/"):
                raise SystemExit(f"error: {where} authorizes {route['method']} {route['path']} as {action}, which is "
                                 f"no route under {endpoint['path']} of its own action in {scope}")
        (first, *others), (located, *alternatives) = routes, routed_located(source, routes)
        operations[operation] = {"method": first["method"], "requestUri": first["path"],
                                 **({"located": located} if located else {})}
        for route, members in zip(others, alternatives):
            operations[operation].setdefault("alternatives", []).append(
                {**({"method": route["method"]} if route["method"] != first["method"] else {}),
                 "requestUri": route["path"], "located": members})
    return {
        "credentialScope": scope,
        "documented": {"page": source["_source"]["page"],
                       "routes": (where.relative_to(REPO_ROOT) if where.is_relative_to(REPO_ROOT) else where).as_posix()},
        "operations": dict(sorted(operations.items())),
    }


def routed_sources() -> dict[str, dict]:
    """The file each endpoint `ROUTED` reads vendors, by the endpoint, with the APIs `MEASURED_ROUTED` authorizes
    (`measured_routed`)."""
    return {name: measured_routed(name, json.loads(path.read_text(encoding="utf-8"))) for name, path in ROUTED.items()}


def measured_routed(name: str, source: dict) -> dict:
    """The file an endpoint `ROUTED` reads vendors (`source`), each API it leaves unlinked (`unlinked`) authorized as
    the action `MEASURED_ROUTED` gives its page. An entry without a link to its evidence, for a page the file does not
    leave unlinked, or of an action the file gives no link landing on no API's page, fails the generation, as does an
    API left unlinked that no entry authorizes, whose routes nothing would check."""
    measured = {page: entry for (endpoint, page), entry in MEASURED_ROUTED.items() if endpoint == name}
    unlinked = source.get("unlinked", {"apis": [], "actions": {}})
    apis = {api["page"]: api for api in unlinked["apis"]}
    for page, (action, evidence) in measured.items():
        if "https://" not in evidence:
            raise SystemExit(f"error: MEASURED_ROUTED gives {action} for {page} with no link to its evidence")
        if page not in apis:
            raise SystemExit(f"error: MEASURED_ROUTED gives {action} for {page}, which {name}'s file does not leave "
                             f"unlinked: take it out")
        if action not in unlinked["actions"]:
            raise SystemExit(f"error: MEASURED_ROUTED gives {action} for {page}, which {name}'s file gives no link "
                             f"landing on no API's page: take it out")
    left = [api["page"] for page, api in apis.items() if page not in measured]
    if left:
        raise SystemExit(f"error: {name}'s file leaves {left} unlinked, which no action authorizes: find what AWS "
                         f"documents of each and measure it in MEASURED_ROUTED")
    if not measured:
        return source
    authorized = dict(source["authorized"])
    authorized["apis"] = authorized.get("apis", []) + [
        {"name": api["name"], "page": page, "action": measured[page][0], "routes": api["routes"]}
        for page, api in apis.items()]
    return dict(source, authorized=authorized)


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
    for name in sorted(models, key=lambda key: (client_of(key), key != client_of(key), key)):
        model = models[name]
        if model["metadata"].get("protocol") not in REST_PROTOCOLS:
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
            denial_status(name, model, older)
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
        left_out = NOT_ROUTED.get(name, {})
        gone = sorted(set(left_out) - set(model["operations"]))
        if gone:
            raise SystemExit(f"error: NOT_ROUTED names {', '.join(gone)}, which {name} does not have")
        if left_out:
            routes[name]["notRouted"] = dict(sorted(left_out.items()))
        denial_status(name, model, routes[name])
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
        "notRead": dict(sorted(NOT_READ.items())),
        "models": routes,
    }


def model_routes(name: str, model: dict, signed: dict[str, str], held: dict | None) -> dict[str, dict]:
    """The route of each operation of the model, an API version of `name`, but those signed for another service or left out (`NOT_ROUTED`): with
    its legacy alternatives (`held`), and the bare `/tags` route for a shared tags route of `name`."""
    shared = SHARED_ROUTES.get(name, frozenset())
    operations = {}
    for operation in sorted(model["operations"]):
        if operation in signed or operation in NOT_ROUTED.get(name, {}):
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


def denial_status(name: str, model: dict, entry: dict) -> None:
    """Record the access-denied HTTP status the model declares on its entry. Models of one credential scope may declare
    different ones: Kinesis Video Streams' answers 401 and its WebRTC storage's 403."""
    denied = access_denied_error(model)
    if denied is None:
        return
    status = denied["status"]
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
    for name in model_names(data):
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
    being its operation; so no two of them may require the same, unless they are one model's and all but one are
    deprecated (Lex V1's deprecated StartImport is not Lex V2's ListImports, which has its path), and what any two
    require together must be what one of them requires: then the operations a request satisfies always include one
    requiring all the others do. S3's PutObject, CopyObject (`x-amz-copy-source`), UploadPart (`partNumber` and
    `uploadId`) and UploadPartCopy (all three) qualify; two operations requiring `a` and `b`, with none requiring both,
    do not."""
    grouped: dict[tuple, dict[frozenset, list[tuple[str, bool, str]]]] = {}
    for name, model in routes.items():
        for operation, route in [each for _, operations in versions_of(model) for each in operations.items()]:
            for variant in [route, *route.get("alternatives", [])]:
                requires = route.get("requires", {}) if variant is route else {}
                key = (model["credentialScope"],) + route_key(variant.get("method", route["method"]),
                                                              variant["requestUri"])
                needs = frozenset([f"?{parameter}" for parameter in requires.get("query", [])]
                                  + [f"{header}:" for header in requires.get("headers", [])])
                entry = (operation, variant is route and bool(route.get("deprecated")), name)
                operations = grouped.setdefault(key, {}).setdefault(needs, [])
                if entry not in operations:
                    operations.append(entry)
    found = []
    for key, by_needs in sorted(grouped.items()):
        named = sorted({operation for operations in by_needs.values() for operation, _, _ in operations})
        if len(named) < 2:
            continue
        same = [operations for operations in by_needs.values()
                if len({operation for operation, _, _ in operations}) > 1
                and (len({operation for operation, deprecated, _ in operations if not deprecated}) != 1
                     or len({name for _, _, name in operations}) > 1)]
        unjoined = [(a, b) for a in by_needs for b in by_needs if (a | b) not in by_needs]
        if same or unjoined:
            found.append(f"{key[0]} {key[1]} {'/'.join(key[2])}: {', '.join(named)}")
    return found


def operation_inputs(models: dict[str, dict], data: Path | None = None):
    """The members of an operation's request, by the credential scope and name of the operation, in the latest model
    of the scope that has the operation, or else in the latest model in `data` named as the scope and authorized under
    it (Glue's, whose JSON protocol no REST route reads), and each member of a member that is a structure, by its
    dotted path (`TableInput.Name`); none for an operation no such model has."""
    @functools.cache
    def own(scope: str) -> dict:
        if data is None or not (data / scope).is_dir():
            return {}
        model = load_model(latest_model_dir(data, scope))
        return {scope: model} if credential_scope(model) == scope else {}

    def inputs(scope: str, operation: str) -> set[str]:
        for key, model in [*models.items(), *own(scope).items()]:
            if VERSION_MARK in key or credential_scope(model) != scope or operation not in model["operations"]:
                continue
            shapes = model["shapes"]
            shape = model["operations"][operation].get("input", {}).get("shape")
            top = shapes.get(shape, {}).get("members", {}) if shape else {}
            return set(top) | {f"{name}.{nested}" for name, member in top.items()
                               for nested in shapes.get(member["shape"], {}).get("members", {})}
        return set()
    return inputs


def load_models(data: Path) -> dict[str, dict]:
    """Every API version of each model whose REST routes are read (`versioned_models`)."""
    return {key: model for name in model_names(data) for key, model in versioned_models(data, name).items()}


def render(doc: dict) -> str:
    """The document with one operation to a line, so a model's routes read as a table."""
    lines = ["{", f'  "_source": {json.dumps(doc["_source"])},', f'  "notRead": {json.dumps(doc["notRead"])},',
             '  "models": {']
    models = list(doc["models"].items())
    for index, (name, model) in enumerate(models):
        lines.append(f"    {json.dumps(name)}: {{")
        lines.append(f'      "credentialScope": {json.dumps(model["credentialScope"])},')
        # A routed endpoint's page gives it no API version.
        if "apiVersion" in model:
            lines.append(f'      "apiVersion": {json.dumps(model["apiVersion"])},')
        if "accessDeniedStatus" in model:
            lines.append(f'      "accessDeniedStatus": {model["accessDeniedStatus"]},')
        if "documented" in model:
            lines.append(f'      "documented": {json.dumps(model["documented"])},')
        if "legacyRoutes" in model:
            lines.append(f'      "legacyRoutes": {json.dumps(model["legacyRoutes"])},')
        if "notRouted" in model:
            lines.append(f'      "notRouted": {json.dumps(model["notRouted"])},')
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


def verify_documented(vendored: dict[str, dict], fetch=fetch_url, inputs=None) -> int:
    """Whether each documented endpoint's page and definitions still give the vendored routes, the retrieval date
    aside."""
    stale = []
    for name, spec in DOCUMENTED.items():
        fresh = build_documented(spec, fetch, inputs)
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
        return max(verify_documented(carried_documented(current), inputs=operation_inputs(models, data)),
                   verify_legacy(vendored, models))
    documented = {name: build_documented(spec, inputs=operation_inputs(models, data))
                  for name, spec in DOCUMENTED.items()} if args.fetch_documented else carried_documented(current)
    documented |= {name: build_routed(source, models, ROUTED[name]) for name, source in routed_sources().items()}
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
