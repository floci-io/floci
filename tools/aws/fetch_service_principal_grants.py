#!/usr/bin/env python3
"""Vendor the policy statements AWS's guides give a resource's policy to let a service act on it into
tools/aws/sources/service-principal-grants.json, a source of the IAM tables.

A service delivering to another's resource (SES publishing to an SNS topic, IAM publishing a delegation request's
notifications, SNS sending a topic's notifications to an SQS queue or a Lambda function) is let in by the resource's
policy, as the service principal. Neither the Service Reference nor botocore says what that policy must allow; each
delivering service's guide gives the statement to add:

    To receive delegation request notifications, you must configure your SNS topic to grant IAM permissions to publish
    messages to it. Add the following policy statement to your SNS topic policy:

    {"Version": "2012-10-17", "Statement": [{"Sid": "AllowIAMServiceToPublish", "Effect": "Allow",
      "Principal": {"Service": "iam.amazonaws.com"}, "Action": "SNS:Publish", ...}]}

    https://docs.aws.amazon.com/IAM/latest/UserGuide/temporary-delegation-building-integration.html

This script copies every statement of every page's policies that allows a service principal, a policy document's, a
statement standing alone, and a Lambda permission's (its "Principal" a string), with the actions and resources it
names as the page gives them (`grants`). CLI examples are not policy statements. A page of `PAGES` giving no such
statement, or a non-command block naming a service principal that is not JSON, is refused so a layout change cannot
drop a check. Every page the table of contents of a guide of `GUIDES` lists is read too, its statements taken where it
gives any, and each guide must give one somewhere: the SES developer guide gives them on many pages, for receipt
rules, event destinations, imports and Mail Manager, and the Amazon Managed Service for Prometheus user guide for the
roles a scraper assumes beside its scripts and command outputs.

A page that lets a service assume a role (a statement allowing the service principal sts:AssumeRole) gives that role's
policy beside it, its statements naming no principal:

    The following permission policy must be pasted into the IAM role's inline policy editor ...
    The following trust policy should be added into the Trust relationships of the IAM role to allow SES ...

    https://docs.aws.amazon.com/ses/latest/dg/receiving-email-permissions.html

Those statements are copied too, with the service whose role they are and the `aws:SourceArn` its trust there names,
what the service assumes the role for (`rolePolicies`).

Every statement of every page read allowing an AWS principal, an account, a user or a role, is copied as well, with
the principals, actions, resources and conditions it names (`awsPrincipalGrants`). Among them is the trust a role gives
another role a service acts as, conditioning the request on the resource the service acts for, as the AMP user
guide's cross-account setup does:

    {"Effect": "Allow", "Principal": {"AWS": "arn:aws:iam::111122223333:role/Source"}, "Action": "sts:AssumeRole",
     "Condition": {"StringEquals": {"sts:ExternalId": "arn:aws:aps:aws-region:111122223333:scraper/scraper-id"}}}

    https://docs.aws.amazon.com/prometheus/latest/userguide/prom-msk-integration.html

An AWS service publishing to a topic encrypted with a customer managed key needs the key's policy to let it, as the
Amazon SNS developer guide says once for every such service, naming the service by a placeholder its table fills:

    To allow the AWS service to have the kms:GenerateDataKey* and kms:Decrypt permissions, add the following statement
    to the KMS policy. {... "Principal": {"Service": "service.amazonaws.com"}, ...}
    Event source | Service principal
    Amazon Simple Email Service | ses.amazonaws.com
    ... Refer to service specific documentation list (above) for exact details in each case.

    https://docs.aws.amazon.com/sns/latest/dg/sns-key-management.html#compatibility-with-aws-services

That statement's actions are copied with each row's principals and the page its event source links, at the address
the page gives itself as canonical (`topicKeys`). Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_service_principal_grants.py           # rewrite the vendored file
    python3 tools/aws/fetch_service_principal_grants.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import html
import json
import re
import sys
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path
from urllib.error import HTTPError

import vendored_sources
from fetch_bedrock_reranking_permissions import Pages
from fetch_eks_conditions import fetch_url

PAGES = (
    "https://docs.aws.amazon.com/IAM/latest/UserGuide/temporary-delegation-building-integration.html",
    "https://docs.aws.amazon.com/sns/latest/dg/subscribe-sqs-queue-to-sns-topic.html",
    "https://docs.aws.amazon.com/sns/latest/dg/sns-configure-dead-letter-queue.html",
    "https://docs.aws.amazon.com/AmazonS3/latest/userguide/grant-destinations-permissions-to-s3.html",
    "https://docs.aws.amazon.com/lambda/latest/dg/permissions-function-services.html",
    "https://docs.aws.amazon.com/prometheus/latest/userguide/AMP-alertmanager-receiver-AMPpermission.html",
)
GUIDES = ("https://docs.aws.amazon.com/ses/latest/dg/", "https://docs.aws.amazon.com/prometheus/latest/userguide/")
TOPIC_KEYS_PAGE = "https://docs.aws.amazon.com/sns/latest/dg/sns-key-management.html"
TOPIC_KEYS_SECTION = "compatibility-with-aws-services"
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/service-principal-grants.json"
FIELDS = ("grants", "rolePolicies", "awsPrincipalGrants", "topicKeys")
PRE_RE = re.compile(r"<pre[^>]*>(?P<pre>.*?)</pre>", re.S)
SERVICE_PRINCIPAL_RE = re.compile(r"^(?P<service>[a-z0-9-]+(?:\.[a-z0-9-]+)*)\.amazonaws\.com$")
NAMED_PRINCIPAL_RE = re.compile(r"\b(?P<service>[a-z0-9-]+(?:\.[a-z0-9-]+)*)\.amazonaws\.com\b")
REPLACEABLE_RE = re.compile(r'<code class="replaceable">[^<]*</code>')
CANONICAL_RE = re.compile(r'<link rel="canonical" href="(?P<url>[^"]+)"')
SECTION_RE = re.compile(r'<h(?P<level>[1-6]) id="(?P<id>[^"]+)"')
ROW_RE = re.compile(r"<tr>(?P<row>.*?)</tr>", re.S)
CELL_RE = re.compile(r"<td[^>]*>(?P<cell>.*?)</td>", re.S)
LINK_RE = re.compile(r'<a href="(?P<url>[^"]+)"')
TAG_RE = re.compile(r"<[^>]+>")
ASSUME_ROLE = "sts:assumerole"
SOURCE_ARN = "aws:sourcearn"


def _strings(value) -> list[str]:
    return [value] if isinstance(value, str) else [each for each in value or [] if isinstance(each, str)]


def _statements(block) -> list[dict]:
    """The statements of a policy document, whose Statement the IAM policy grammar lets be one statement or a list of
    them, or the block itself where it is one statement or a Lambda permission."""
    if isinstance(block, dict) and "Statement" in block:
        statements = block["Statement"] if isinstance(block["Statement"], list) else [block["Statement"]]
        return [each for each in statements if isinstance(each, dict)]
    return [block] if isinstance(block, dict) and "Principal" in block and "Action" in block else []


def _services(statement: dict) -> list[str]:
    """The services a statement's principal names, without `.amazonaws.com`."""
    principal = statement.get("Principal")
    named = _strings(principal.get("Service")) if isinstance(principal, dict) else _strings(principal)
    return [match.group("service") for match in map(SERVICE_PRINCIPAL_RE.match, named) if match]


def _text(fragment: str) -> str:
    return html.unescape(TAG_RE.sub("", fragment))


def _page_statements(url: str, page: str, strict: bool = True) -> list[dict]:
    """Every allowing statement of the page's policies, a principal's or none's. A block naming a service principal
    that is no JSON fails, its layout having changed, unless the page is one only searched (`strict` false), whose
    scripts and command outputs are no policies."""
    found = []
    for pre in PRE_RE.finditer(page):
        block = _text(pre.group("pre"))
        if block.lstrip().startswith("aws "):
            continue
        try:
            parsed = json.loads(block)
        except ValueError as e:
            if ".amazonaws.com" not in block or not strict:
                continue
            raise ValueError(f"{url} gives a block naming a service principal that is no JSON ({e}): its layout "
                             f"changed") from e
        found.extend(statement for statement in _statements(parsed) if statement.get("Effect", "Allow") == "Allow")
        if isinstance(parsed, dict) and "Statement" in parsed:
            continue
        if isinstance(parsed, dict) and "Action" in parsed and "Principal" not in parsed and "Effect" in parsed:
            found.append(parsed)
    return found


def _entry(url: str, service: str, statement: dict) -> dict:
    return {"page": url, "service": service, "actions": _strings(statement.get("Action")),
            "resources": _strings(statement.get("Resource"))}


def read_grants(url: str, page: str, required: bool = True) -> list[dict]:
    """Each statement of the page allowing a service principal, with the actions and resources it names. A page that
    must give one and gives none fails, its layout having changed."""
    grants = [_entry(url, service, statement) for statement in _page_statements(url, page, required)
              for service in _services(statement)]
    if required and not grants:
        raise ValueError(f"{url} gives no policy statement allowing a service principal: its layout changed")
    return grants


def _source_arns(statement: dict) -> list[str]:
    """What a statement's conditions give `aws:SourceArn`, under any operator, its key in any case."""
    return [value for operator in (statement.get("Condition") or {}).values() if isinstance(operator, dict)
            for key, values in operator.items() if key.lower() == SOURCE_ARN for value in _strings(values)]


def read_role_policies(url: str, page: str) -> list[dict]:
    """Each statement naming no principal of a page that lets a service assume a role, as that service's role's,
    with the actions and resources it names and the `aws:SourceArn` the page's trust for the service names
    (`sources`): what the service assumes the role for, a configuration set for SES's Firehose event destination."""
    statements = _page_statements(url, page, strict=False)
    sources: dict[str, list[str]] = {}
    for statement in statements:
        if any(action.lower() == ASSUME_ROLE for action in _strings(statement.get("Action"))):
            for service in _services(statement):
                named = sources.setdefault(service, [])
                named.extend(arn for arn in _source_arns(statement) if arn not in named)
    return [dict(_entry(url, service, statement), sources=sources[service]) for service in sorted(sources)
            for statement in statements if "Principal" not in statement]


def read_aws_principal_grants(url: str, page: str) -> list[dict]:
    """Each statement of the page allowing an AWS principal (`"Principal": {"AWS": ...}`), with the principals,
    actions, resources and conditions it names."""
    return [{"page": url, "principals": _strings(statement["Principal"].get("AWS")),
             "actions": _strings(statement.get("Action")), "resources": _strings(statement.get("Resource")),
             "conditions": statement.get("Condition") or {}}
            for statement in _page_statements(url, page, strict=False)
            if isinstance(statement.get("Principal"), dict) and "AWS" in statement["Principal"]]


def _section(page: str, section: str) -> str:
    """The part of a page under the heading with the id `section`, up to the next heading of its level or above."""
    start = next((found for found in SECTION_RE.finditer(page) if found.group("id") == section), None)
    if start is None:
        raise ValueError(f"{TOPIC_KEYS_PAGE} has no heading '{section}': its layout changed")
    level = int(start.group("level"))
    end = next((found.start() for found in SECTION_RE.finditer(page, start.end())
                if int(found.group("level")) <= level), len(page))
    return page[start.end():end]


def canonical(url: str, fetch) -> str:
    """The address the page at `url` gives itself as canonical, `url` where it gives none or cannot be read. A page
    AWS does not serve is absent from the pages read before, which answer a KeyError for it."""
    try:
        found = CANONICAL_RE.search(fetch(url))
    except (HTTPError, KeyError):
        return url
    return found.group("url") if found else url


def read_topic_keys(page: str, fetch) -> dict:
    """The actions the SNS developer guide's statements for AWS services publishing to an encrypted topic allow, a
    service principal its table names (one statement plain, one under the confused deputy keys, the same actions
    both), with each row of the table: the principals it names and the page its event source links."""
    section = _section(page, TOPIC_KEYS_SECTION)
    statements = [statement for pre in PRE_RE.finditer(section)
                  if REPLACEABLE_RE.search(pre.group("pre"))
                  for statement in _statements(json.loads(_text(pre.group("pre")))) if _services(statement)]
    actions = {tuple(_strings(statement.get("Action"))) for statement in statements}
    if len(actions) != 1:
        raise ValueError(f"{TOPIC_KEYS_PAGE} gives the service its table names {sorted(actions)}, not one list of "
                         f"actions: its layout changed")
    sources = []
    for row in ROW_RE.finditer(section):
        cells = CELL_RE.findall(row.group("row"))
        if len(cells) != 2:
            continue
        principals = [found.group("service") for found in NAMED_PRINCIPAL_RE.finditer(_text(cells[1]))]
        link = LINK_RE.search(cells[0])
        if principals and link:
            sources.append({"principals": principals, "page": canonical(html.unescape(link.group("url")), fetch)})
    if not sources:
        raise ValueError(f"{TOPIC_KEYS_PAGE} lists no event source with its principal: its layout changed")
    return {"page": TOPIC_KEYS_PAGE + "#" + TOPIC_KEYS_SECTION, "actions": list(actions.pop()), "sources": sources}


def guide_urls(fetch) -> list[str]:
    """Every page the table of contents of each guide of `GUIDES` lists."""
    from fetch_sns_source_keys import guide_pages
    return [url for guide in GUIDES for url in guide_pages(fetch(guide + "toc-contents.json"), guide)]


def build(fetch) -> dict:
    urls = list(PAGES) + guide_urls(fetch)
    grants = [grant for url in PAGES for grant in read_grants(url, fetch(url))]
    discovered = [url for url in urls if url not in PAGES]
    grants += [grant for url in discovered for grant in read_grants(url, fetch(url), required=False)]
    for guide in GUIDES:
        if not any(grant["page"] in discovered and grant["page"].startswith(guide) for grant in grants):
            raise ValueError(f"no page of {guide} gives a policy statement allowing a service principal: the guide's "
                             f"layout changed")
    return {
        "_source": {
            "pages": list(PAGES) + [guide + "toc-contents.json" for guide in GUIDES] + [TOPIC_KEYS_PAGE],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every statement of each page's policies allowing a service principal, with the actions and "
                    "resources it names, copied as the page gives them; the statements naming no principal of a page "
                    "letting a service assume a role, as that role's, with the aws:SourceArn its trust names; every "
                    "statement allowing an AWS principal, with its principals, actions, resources and conditions; and "
                    "the Amazon SNS developer guide's statement for AWS services publishing to an encrypted topic, with "
                    "the principals and linked page of each event source its table lists.",
        },
        "grants": grants,
        "rolePolicies": [policy for url in urls for policy in read_role_policies(url, fetch(url))],
        "awsPrincipalGrants": [grant for url in urls for grant in read_aws_principal_grants(url, fetch(url))],
        "topicKeys": read_topic_keys(fetch(TOPIC_KEYS_PAGE), fetch),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """Every page of `PAGES`, every page the guides' tables of contents list, read a few at a time, and the SNS page
    on encrypted topics with the pages its table links, by URL."""
    pages = Pages(fetch)
    listed = [url for url in guide_urls(pages) if url not in PAGES]
    with ThreadPoolExecutor(max_workers=4) as workers:
        pages.read.update(zip(listed, workers.map(fetch, listed)))
    build(pages)
    return pages.read


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, fetch_all, FIELDS, fetch, build,
                                "the IAM, SES, SNS, S3 and Lambda guides", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['grants'])} statements, {len(built['rolePolicies'])} role "
                                              f"statements, {len(built['topicKeys']['sources'])} event sources")


if __name__ == "__main__":
    sys.exit(main())
