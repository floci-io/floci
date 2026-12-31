#!/usr/bin/env python3
"""Vendor what pairs S3 Object Lambda's actions with the S3 operations a request through an Object Lambda access point
makes into tools/aws/sources/s3-object-lambda.json, a source of the operations the IAM generators read for the
`s3-object-lambda` namespace.

The Service Reference's `s3-object-lambda` document lists the namespace's actions and no operations. Its `s3` document
lists most S3 object operations as authorized by an `s3-object-lambda` action beside their `s3` ones (HeadObject by
`s3-object-lambda:GetObject`), which is the same answer for a namespace whose requests are another service's
operations as for one whose action AWS checks besides the operation's own (Kafka's CreateTopic and
`kafka-cluster:CreateTopic`). The S3 user guide says which one Object Lambda is:

    Making requests through Amazon S3 Object Lambda Access Points works the same as making requests through other
    access points.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/olap-use.html

and the Service Authorization Reference's actions table links each action to the API reference page of the S3
operation it authorizes:

    GetObject     Grants permission to retrieve objects from Amazon S3     objectlambdaaccesspoint*

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_s3-object-lambda.html

What such a request has S3 ask as the caller, the guide's security page says:

    When you make a request to an Object Lambda Access Point, S3 either invokes Lambda on your behalf, or it delegates
    the request to the supporting access point, depending upon the S3 Object Lambda configuration.

    When invoking requests through an Object Lambda Access Point, you must have the lambda:InvokeFunction permission
    for the configured Lambda function. Similarly, when invoking other API operations through an Object Lambda Access
    Point, you must have the required s3:* permissions.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/olap-security.html

and its policies page grants those requests in an example IAM policy, each statement conditioned on `aws:CalledVia`
naming `s3-object-lambda.amazonaws.com`, on the function's ARN and on the supporting access point's.

This script copies the first sentence (`through`), each action the reference links to a page of the S3 API reference,
with the page (`links`), and each it links elsewhere, with its link (`unlinked`: GetObjectVersionTagging's is a page on
replication), the security page's sentences (`delegation`), and each statement of the policies page's examples that
conditions on `aws:CalledVia`, with its actions, resource and services (`calledVia`). A page no longer saying a
sentence, a reference linking no action to the API reference, and a policies page with no such statement are refused,
so a reworded page fails rather than giving the namespace operations or requests no page gives. Nothing in the output
is written by hand. The generators read it beside the Service Reference's `s3` document
(tools/aws/regen_iam_authorized_actions.py, `with_listed_operations`) and botocore's S3 Control model
(tools/aws/regen_iam_request_resources.py, `record_forwarded`).

Run from anywhere in the repo:
    python3 tools/aws/fetch_s3_object_lambda.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_s3_object_lambda.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_aps_prometheus_routes import action_links, service_prefix
from fetch_eks_conditions import fetch_url
from fetch_s3_access_points import paragraphs, sentences

REFERENCE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_s3-object-lambda.html"
USE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/olap-use.html"
SECURITY = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/olap-security.html"
POLICIES = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/olap-policies.html"
API = "https://docs.aws.amazon.com/AmazonS3/latest/API/"
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/s3-object-lambda.json"
# What --verify compares, the file's date aside.
FIELDS = ("through", "links", "unlinked", "delegation", "calledVia")
# The tables read from the file: each generator reading it through `fetch_references`, and request condition keys
# through the request resource table, in the order they are synced.
SYNC = ("iam-authorized-actions-sync iam-passed-roles-sync iam-passed-network-connectors-sync iam-tag-on-create-sync "
        "iam-request-resources-sync request-condition-keys-sync")
THROUGH = ("Making requests through Amazon S3 Object Lambda Access Points works the same as making requests through "
           "other access points.")
DELEGATION = ("When you make a request to an Object Lambda Access Point, S3 either invokes Lambda on your behalf, or "
              "it delegates the request to the supporting access point, depending upon the S3 Object Lambda "
              "configuration.",
              "When invoking requests through an Object Lambda Access Point, you must have the lambda:InvokeFunction "
              "permission for the configured Lambda function.",
              "Similarly, when invoking other API operations through an Object Lambda Access Point, you must have the "
              "required s3:* permissions.",
              "Without these permissions, requests to invoke Lambda or delegate to S3 will fail with HTTP 403 "
              "(Forbidden) errors.")
CALLED_VIA = "aws:CalledVia"
PRE_RE = re.compile(r"<pre[^>]*>(?P<pre>.*?)</pre>", re.S)


def through(page: str) -> list[dict]:
    """The user guide's sentence saying a request through an Object Lambda access point is one through an access
    point."""
    found = [{"page": USE, "sentence": sentence} for paragraph in paragraphs(page) for sentence in sentences(paragraph)
             if sentence == THROUGH]
    if not found:
        raise ValueError(f"{USE} no longer says a request through an Object Lambda access point works as one through "
                         f"other access points")
    return found[:1]


def delegation(page: str) -> list[dict]:
    """The security page's sentences saying what a request through an Object Lambda access point has S3 ask as the
    caller, and what it answers without the permissions."""
    said = {sentence for paragraph in paragraphs(page) for sentence in sentences(paragraph)}
    missing = [sentence for sentence in DELEGATION if sentence not in said]
    if missing:
        raise ValueError(f"{SECURITY} no longer says: {missing}")
    return [{"page": SECURITY, "sentence": sentence} for sentence in DELEGATION]


def _statements(document: object) -> list[dict]:
    statements = document.get("Statement") if isinstance(document, dict) else None
    return statements if isinstance(statements, list) else [statements] if isinstance(statements, dict) else []


def called_via(page: str) -> list[dict]:
    """Each statement of the policies page's example policies that conditions on `aws:CalledVia`: its actions, its
    resource and the services the condition names. A block that is no JSON document holds no policy."""
    found = []
    for pre in PRE_RE.finditer(page):
        try:
            document = json.loads(html.unescape(re.sub(r"<[^>]+>", "", pre.group("pre"))))
        except ValueError:
            continue
        for statement in _statements(document):
            services = [value for operator in (statement.get("Condition") or {}).values() if isinstance(operator, dict)
                        for key, values in operator.items() if key == CALLED_VIA
                        for value in (values if isinstance(values, list) else [values])]
            if not services:
                continue
            actions, resource = statement.get("Action"), statement.get("Resource")
            if statement.get("Effect") != "Allow" or not isinstance(resource, str):
                raise ValueError(f"{POLICIES} conditions a statement on {CALLED_VIA} that allows no one resource: "
                                 f"{statement}")
            found.append({"page": POLICIES, "actions": actions if isinstance(actions, list) else [actions],
                          "resource": resource, "calledVia": services})
    if not found:
        raise ValueError(f"{POLICIES} gives no example statement conditioned on {CALLED_VIA}: its layout changed")
    return found


def build(fetch) -> dict:
    reference, use = fetch(REFERENCE), fetch(USE)
    linked = action_links(reference, REFERENCE, service_prefix(reference))
    links = {action: url for action, url in sorted(linked.items()) if url.startswith(API)}
    if not links:
        raise ValueError(f"{REFERENCE} links no action to the S3 API reference: its layout changed")
    return {
        "_source": {
            "page": REFERENCE,
            "also": [USE, SECURITY, POLICIES],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The S3 user guide's sentence saying a request through an Object Lambda access point works as "
                    "one through other access points; each action the Service Authorization Reference links to a "
                    "page of the S3 API reference, with the page; each it links elsewhere, with its link; the "
                    "security page's sentences on what such a request has S3 ask as the caller; and each statement "
                    "of the policies page's example policies conditioned on aws:CalledVia.",
        },
        "through": through(use),
        "links": links,
        "unlinked": {action: url for action, url in sorted(linked.items()) if not url.startswith(API)},
        "delegation": delegation(fetch(SECURITY)),
        "calledVia": called_via(fetch(POLICIES)),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The pages, by URL."""
    return {url: fetch(url) for url in (REFERENCE, USE, SECURITY, POLICIES)}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, fetch_all, FIELDS, fetch, build,
                                "the Service Authorization Reference and the S3 user guide", SYNC,
                                lambda built: f"{len(built['links'])} actions linked to the S3 API reference, "
                                              f"{len(built['unlinked'])} elsewhere, "
                                              f"{len(built['calledVia'])} statements conditioned on {CALLED_VIA}")



if __name__ == "__main__":
    sys.exit(main())
