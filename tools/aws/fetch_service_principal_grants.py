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
roles a scraper assumes beside its scripts and command outputs. The AWS Amplify and Amplify Hosting user guides give
them for the bucket a site is deployed from and for the roles of an app, an environment and a network connector, and
the CloudWatch Logs user guide for the bucket, stream or log group a service's logs are delivered to.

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

A service that takes a chain of roles, each assuming the next, gives the two halves of a hop on one page: the policy of
the role assuming, on the role it assumes, and the trust of the role assumed, for the role assuming it or the AWS
account owning that role, as the Amazon Redshift management guide does for RoleA and RoleB:

    {"Effect": "Allow", "Action": ["sts:AssumeRole"], "Resource": "arn:aws:iam::111122223333:role/RoleB"}
    {"Effect": "Allow", "Action": "sts:AssumeRole", "Principal": {"AWS": "arn:aws:iam::111122223333:role/RoleA"}}
    {"Effect": "Allow", "Action": "sts:AssumeRole", "Principal": {"AWS": "arn:aws:iam::123456789012:root"}}

    https://docs.aws.amazon.com/redshift/latest/mgmt/authorizing-redshift-service-chaining-roles.html

Both kinds of statement of the page on each service's chains of roles are copied with the service it is the page of
(`roleChains`). A page missing either half is refused, its layout having changed.

An AWS service publishing to a topic encrypted with a customer managed key needs the key's policy to let it, as the
Amazon SNS developer guide says once for every such service, naming the service by a placeholder its table fills:

    To allow the AWS service to have the kms:GenerateDataKey* and kms:Decrypt permissions, add the following statement
    to the KMS policy. {... "Principal": {"Service": "service.amazonaws.com"}, ...}
    Event source | Service principal
    Amazon Simple Email Service | ses.amazonaws.com
    ... Refer to service specific documentation list (above) for exact details in each case.

    https://docs.aws.amazon.com/sns/latest/dg/sns-key-management.html#compatibility-with-aws-services

That statement's actions are copied with each row's principals and the page its event source links, at the address
the page gives itself as canonical (`topicKeys`).

A procedure of a guide page ending in the operation it prepares gives the statements that operation needs, the
resource's policy letting the service act for it:

    Give SES permission to read the Amazon S3 object. When applied to an Amazon S3 bucket, the following policy gives
    SES permission to read that bucket. ...
    Give SES permission to use your AWS KMS key. ... SES can only attain permission from a customer managed key, not a
    default KMS key. ... {"Sid": "AllowSESToDecrypt", "Effect": "Allow", "Principal": {"Service": "ses.amazonaws.com"},
    "Action": ["kms:Decrypt"], "Resource": "*"}
    Use the CreateImportJob operation in the SES API v2.

    https://docs.aws.amazon.com/ses/latest/dg/sending-email-suppression-list.html

Each statement of such a procedure allowing a service principal is copied with the operation and its conditions
(`operationGrants`). A step announcing a policy it no longer shows, as these pages' bucket policy, is read from the
page's source as the guide's archive keeps it (`ARCHIVES`), under the same sentence, and the archived page is named
beside it:

    When applied to an Amazon S3 bucket, the following policy gives SES permission to read that bucket. ...
    {"Sid": "AllowSESGet", "Effect": "Allow", "Principal": {"Service": "ses.amazonaws.com"},
     "Action": "s3:GetObject", "Resource": "arn:aws:s3:::BUCKET-NAME/OBJECT-NAME",
     "Condition": {"StringEquals": {"aws:Referer": "AWSACCOUNTID"}}}

    https://github.com/awsdocs/amazon-ses-developer-guide/blob/5b3d6427a09a/doc-source/sending-email-suppression-list.md

What such a condition's value stands for the guide says where it spells the value in an ARN: the account field of
"arn:aws:kms:REGION:AWSACCOUNTID:alias/aws/ses" holds AWSACCOUNTID, and "if your AWS account ID is 123456789012 ... the
ARN of the default KMS key would be arn:aws:kms:us-east-1:123456789012:alias/aws/ses"
(https://docs.aws.amazon.com/ses/latest/dg/receiving-email-action-s3.html). Each value a page spells in the account
field of an ARN that is no account ID is copied, once a page, with the first ARN spelling it (`accountFields`).

A guide gives the principal a service calls as from an opt-in Region in a table of the Regions, as AMP's page on its
alert manager's SNS topic does:

    The following table lists the opt-in Regions and their corresponding Regional service principals:
    Region name            Region        Regional service principal
    Africa (Cape Town)     af-south-1    af-south-1.aps.amazonaws.com
    ...

    https://docs.aws.amazon.com/prometheus/latest/userguide/AMP-alertmanager-receiver-AMPpermission.html

Each row of every such table on a page read is copied with its Region and principal (`regionalPrincipals`).

A guide may instead give the form of the principal a service acts as from any opt-in Region, whatever Region the
resource is in, as the Amazon Redshift management guide does for audit logging to a bucket:

    Regions that aren't enabled by default, also known as "opt-in" Regions, require a Region-specific service principal
    name. For these, the service-principal name includes the region, in the format redshift.region.amazonaws.com.

    https://docs.aws.amazon.com/redshift/latest/mgmt/db-auditing.html#db-auditing-enable-logging

Each such form is copied with its page (`optInPrincipalFormats`).

A service's guide gives the policy of a role the service uses without its trust, which it describes in words, as the
Amazon Redshift database developer guide does for the role reading a Kinesis stream into a materialized view:

    Create an IAM role with a trust policy that allows your Amazon Redshift cluster or Amazon Redshift Serverless
    workgroup to assume the role. ... After it is created, the role should have the following IAM policy, which
    provides permission for communication with the Amazon Kinesis data stream.

    https://docs.aws.amazon.com/redshift/latest/dg/materialized-view-streaming-ingestion-getting-started.html

Every page of a guide of `ROLE_GUIDES` whose text names an IAM role and the guide's service in one sentence is read, and
each of its statements naming no principal copied with that sentence and the service (`guideRolePolicies`). The guide's
other statements are not: they are of other guides' subjects, and `grants` says what a resource's policy gives a service
whatever the page.

Nothing in the output is written by hand.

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
GUIDES = ("https://docs.aws.amazon.com/ses/latest/dg/", "https://docs.aws.amazon.com/prometheus/latest/userguide/",
          "https://docs.aws.amazon.com/redshift/latest/mgmt/",
          "https://docs.aws.amazon.com/amplify/latest/userguide/",
          "https://docs.aws.amazon.com/amplify/hosting/userguide/",
          "https://docs.aws.amazon.com/AmazonCloudWatch/latest/logs/")
# The source of a guide, pinned, where its live pages announce a policy they no longer show (`operationGrants`): the SES
# developer guide's, which AWS archived on GitHub.
ARCHIVES = {"https://docs.aws.amazon.com/ses/latest/dg/":
            "https://raw.githubusercontent.com/awsdocs/amazon-ses-developer-guide/5b3d6427a09a/doc-source/"}
# What a service's guides say of a chain of roles (`roleChains`): the title of the page giving the policies of a hop, how
# many roles one takes, and whose role the first can be, one attached to the service's cluster.
CHAIN_TITLE = "Chaining IAM roles in {name}"
CHAIN_MAXIMUM_RE = re.compile(r"You can chain (?:a maximum of|up to) (?P<maximum>\d+) roles\b")
CHAIN_ATTACHED = ("An IAM role can be associated with an {name} cluster only if both the IAM role and the cluster are "
                  "owned by the same AWS account.")
# A guide's changelog, which keeps what the guide said before.
HISTORY_TITLE = "<title>Document history - "
# The IAM User Guide's page saying a role of another account is assumed within one partition alone (`roleDelegation`).
DELEGATION_PAGE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/access_policies-cross-account-resource-access.html"
DELEGATION = ("IAM roles and resource-based policies delegate access across accounts only within a single partition.")
# The guide giving the policies of the roles a service uses, by the service, with the name the guide calls it by
# (`guideRolePolicies`).
ROLE_GUIDES = {"redshift": ("https://docs.aws.amazon.com/redshift/latest/dg/", "Amazon Redshift"),
               "amplifygen3": ("https://docs.aws.amazon.com/amplify/latest/userguide/", "Amplify")}
# The services of `ROLE_GUIDES` that take a chain of roles (`roleChains`).
CHAINING = ("redshift",)
TOPIC_KEYS_PAGE = "https://docs.aws.amazon.com/sns/latest/dg/sns-key-management.html"
TOPIC_KEYS_SECTION = "compatibility-with-aws-services"
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/service-principal-grants.json"
FIELDS = ("grants", "rolePolicies", "awsPrincipalGrants", "topicKeys", "operationGrants", "accountFields",
          "regionalPrincipals", "optInPrincipalFormats", "guideRolePolicies", "roleChains", "roleDelegation")
PRE_RE = re.compile(r"<pre[^>]*>(?P<pre>.*?)</pre>", re.S)
SERVICE_PRINCIPAL_RE = re.compile(r"^(?P<service>[a-z0-9-]+(?:\.[a-z0-9-]+)*)\.amazonaws\.com$")
NAMED_PRINCIPAL_RE = re.compile(r"\b(?P<service>[a-z0-9-]+(?:\.[a-z0-9-]+)*)\.amazonaws\.com\b")
REPLACEABLE_RE = re.compile(r'<code class="replaceable">[^<]*</code>')
CANONICAL_RE = re.compile(r'<link rel="canonical" href="(?P<url>[^"]+)"')
SECTION_RE = re.compile(r'<h(?P<level>[1-6]) id="(?P<id>[^"]+)"')
ROW_RE = re.compile(r"<tr>(?P<row>.*?)</tr>", re.S)
TABLE_RE = re.compile(r"<table\b[^>]*>(?P<table>.*?)</table>", re.S)
HEADER_CELL_RE = re.compile(r"<th[^>]*>(?P<cell>.*?)</th>", re.S)
REGION_COLUMN = "Region"
REGIONAL_PRINCIPAL_COLUMN = "Regional service principal"
REGION_ID_RE = re.compile(r"^[a-z]{2}(?:-[a-z]+)+-\d+$")
# A Regional service principal of any partition: its DNS suffix is the Region's partition's, which the generator checks
# against partitions.json.
REGIONAL_PRINCIPAL_RE = re.compile(r"^[a-z0-9-]+(?:\.[a-z0-9-]+)+$")
# The form of a service's principal in every opt-in Region, as a page's text gives it, its Region a placeholder.
OPT_IN_FORMAT_RE = re.compile(r"opt-in\W+Regions,? require a Region-specific service[ -]principal name\b.*?"
                              r"in the format (?P<format>[a-z0-9.-]+\.amazonaws\.com)\b")
REGION_PLACEHOLDER = "region"
CELL_RE = re.compile(r"<td[^>]*>(?P<cell>.*?)</td>", re.S)
LINK_RE = re.compile(r'<a href="(?P<url>[^"]+)"')
TAG_RE = re.compile(r"<[^>]+>")
PARAGRAPH_RE = re.compile(r"<p\b[^>]*>(?P<text>.*?)</p>", re.S)
LIST_RE = re.compile(r'<(?P<tag>ul|ol) class="itemizedlist"[^>]*>')
LIST_TAG_RE = re.compile(r"<(?P<close>/?)(?P<tag>ul|ol|li)\b[^>]*>")
OPERATION_RE = re.compile(r'^Use the <a href="[^"]*/API_(?P<operation>[A-Za-z0-9]+)\.html">(?P=operation)</a> '
                          r'operation\b')
ANNOUNCED_RE = re.compile(r"[^.]*\bthe following policy\b[^.]*\.")
FENCE_RE = re.compile(r"^\s*```[a-z]*\n(?P<block>.*?)^\s*```", re.S | re.M)
# An ARN up to its account field, the fifth, as the IAM user guide gives the format
# (arn:partition:service:region:account-id:resource), where the field holds no account ID: a letter in it.
ACCOUNT_FIELD_RE = re.compile(r"\barn:[^:\s\"'<>]+:[a-z0-9-]+:[^:\s\"'<>]*:(?P<account>[^:\s\"'<>]*[A-Za-z][^:\s\"'<>]*):")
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


def read_role_chain(service: str, url: str, page: str) -> dict:
    """The statements of the page on `service`'s chains of roles that allow an AWS principal (`"Principal": {"AWS": ...}`),
    the trust of the role a hop assumes (for the role assuming it or its account), or name no principal, the policy of
    the role assuming it, with the principals, actions, resources and conditions each names."""
    trusts, policies = [], []
    for statement in _page_statements(url, page):
        principal = statement.get("Principal")
        principals = _strings(principal.get("AWS")) if isinstance(principal, dict) else []
        resources = _strings(statement.get("Resource"))
        entry = {"principals": principals, "actions": _strings(statement.get("Action")), "resources": resources,
                 "conditions": statement.get("Condition") or {}}
        if isinstance(principal, dict) and "AWS" in principal:
            trusts.append(entry)
        elif principal is None:
            policies.append(entry)
    if not trusts or not policies:
        raise ValueError(f"{url} does not give both the policy of a role assuming another and the trust of the role "
                         f"it assumes: its layout changed")
    return {"service": service, "page": url, "policies": policies, "trusts": trusts}


def _words(page: str) -> str:
    """The text of a page on one line."""
    return " ".join(_text(page).split())


def _sentence(url: str, sentence: str, fetch) -> str:
    """`sentence`, which the page at `url` has to say."""
    if sentence not in _words(fetch(url)):
        raise ValueError(f"{url} does not say '{sentence}': its wording changed")
    return sentence


def role_chains(urls: list[str], fetch) -> list[dict]:
    """What the guides of each service of `CHAINING` say of a chain of roles, from every page the tables of contents
    of its guides list, `urls` holding those of `GUIDES`: the policies of a hop, from the one page the title says is on
    them (`read_role_chain`), how many roles each page saying so lets one take ("You can chain a maximum of 10 roles"), but the guide's changelog, which keeps the numbers of before,
    and the sentence on whose role can be attached to its cluster, which the first of a chain has to be. A service's
    guides missing any of them fail the fetch."""
    found = []
    for service, own in role_guide_urls(fetch).items():
        if service not in CHAINING:
            continue
        guide, name = ROLE_GUIDES[service]
        documentation = guide.split("/latest/")[0] + "/"
        pages = {url: fetch(url) for url in dict.fromkeys(own + [url for url in urls if url.startswith(documentation)])}
        titled = [url for url, page in pages.items()
                  if f"<title>{CHAIN_TITLE.format(name=name)} - " in page]
        limits = [{"page": url, "maximum": maximum} for url, page in pages.items()
                  if HISTORY_TITLE not in page for maximum in dict.fromkeys(
            int(said.group("maximum")) for said in CHAIN_MAXIMUM_RE.finditer(_words(page)))]
        sentence = CHAIN_ATTACHED.format(name=name)
        attached = [url for url, page in pages.items() if sentence in _words(page)]
        if len(titled) != 1 or not limits or len(attached) != 1:
            raise ValueError(f"the guides of {documentation} give a chain of roles the pages {titled}, the limits {limits} "
                             f"and '{sentence}' on {attached}, not one page, a limit and one page: a layout changed")
        found.append(dict(read_role_chain(service, titled[0], pages[titled[0]]), limits=limits,
                          attached={"page": attached[0], "sentence": sentence}))
    return found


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


def _said(text: str) -> str:
    """Text as a page's sentence reads, its markdown escapes, spacing and a service's "Amazon " aside, which one copy
    of a page drops where the other keeps it ("gives Amazon SES permission", "gives SES permission")."""
    return re.sub(r"\bAmazon (?=[A-Z]{2,}\b)", "", " ".join(re.sub(r"\\(.)", r"\1", text).split()))


def _archived(url: str, sentence: str, fetch) -> tuple[str, list[dict]]:
    """The page's archived source (`ARCHIVES`) and the statements of the first block following `sentence` there."""
    guide = next(guide for guide in ARCHIVES if url.startswith(guide))
    source = ARCHIVES[guide] + url[len(guide):].removesuffix(".html") + ".md"
    page = fetch(source)
    said = _said(page)
    at = said.find(_said(sentence))
    if at < 0:
        raise ValueError(f"{source} does not say '{sentence}', which {url} announces a policy by: its layout changed")
    block = FENCE_RE.search(page, _offset(page, said, at))
    try:
        return source, _statements(json.loads(block.group("block"))) if block else []
    except ValueError as e:
        raise ValueError(f"{source} follows '{sentence}' with a block that is no JSON ({e}): its layout changed") \
            from e


def _offset(page: str, said: str, at: int) -> int:
    """Where in `page` the text `_said` gives as `said` reaches its offset `at`, a fenced block after the sentence
    there following it in the page too."""
    words = len(said[:at].split())
    found = list(re.finditer(r"\S+", page))
    return found[words].start() if words < len(found) else len(page)


def _lists(page: str) -> list[list[str]]:
    """The items of each itemized list of `page`, the lists one of its items holds as well, each item whole with the
    lists it holds: a list ends at its own closing tag, not at one closing a list an item holds, and an item opens
    with `<li` whatever its attributes."""
    found = []
    for start in LIST_RE.finditer(page):
        items, depth, begin = [], 0, None
        for tag in LIST_TAG_RE.finditer(page, start.end()):
            closing = bool(tag.group("close"))
            if tag.group("tag") != "li":
                if closing and depth == 0:
                    if begin is not None:
                        items.append(page[begin:tag.start()])
                    break
                depth += -1 if closing else 1
            elif depth == 0 and not closing:
                if begin is not None:
                    items.append(page[begin:tag.start()])
                begin = tag.end()
            elif depth == 0 and begin is not None:
                items.append(page[begin:tag.start()])
                begin = None
        else:
            raise ValueError(f"the list opening at {start.start()} of the page is never closed: its layout changed")
        found.append(items)
    return found


def read_operation_grants(url: str, page: str, fetch) -> list[dict]:
    """Each statement allowing a service principal in a procedure of the page that ends in the operation it prepares
    ("Use the CreateImportJob operation"), with the operation and its conditions; a step announcing a policy it does
    not show is read from the page's archived source under the same sentence, named beside it. A guide with no archive
    reads its steps as they stand. A step is read whole, the lists it holds included (`_lists`)."""
    found = []
    for steps in _lists(page):
        last = OPERATION_RE.match(" ".join(re.sub(r"<(?!/?a\b)[^>]+>", "", steps[-1]).split())) if steps else None
        if last is None:
            continue
        for step in steps[:-1]:
            said = _text(step)
            shown = [(None, statement) for statement in _page_statements(url, step, strict=False)]
            announced = ANNOUNCED_RE.search(" ".join(said.split()))
            if not shown and announced and any(url.startswith(guide) for guide in ARCHIVES):
                source, statements = _archived(url, announced.group(0).strip(), fetch)
                shown = [(source, statement) for statement in statements]
                if not shown:
                    raise ValueError(f"{source} shows no policy under '{announced.group(0).strip()}': its layout "
                                     f"changed")
            for source, statement in shown:
                for service in _services(statement):
                    entry = dict(_entry(url, service, statement), operation=last.group("operation"),
                                 conditions=statement.get("Condition") or {})
                    if source is not None:
                        entry["archived"] = source
                    found.append(entry)
    return found


def read_account_fields(url: str, page: str) -> list[dict]:
    """Each value the page spells in the account field of an ARN that is no account ID, once, with the first ARN
    spelling it up to that field: what the page writes for an account where it names none, as the SES developer
    guide's "arn:aws:kms:REGION:AWSACCOUNTID:alias/aws/ses" ("if your AWS account ID is 123456789012 ...
    arn:aws:kms:us-east-1:123456789012:alias/aws/ses") writes AWSACCOUNTID."""
    found: dict[str, str] = {}
    for match in ACCOUNT_FIELD_RE.finditer(_text(page)):
        found.setdefault(match.group("account"), match.group(0))
    return [{"page": url, "value": value, "arn": arn} for value, arn in found.items()]


def read_regional_principals(url: str, page: str) -> list[dict]:
    """Each row of each table of the page with a Region column and a Regional service principal column, with the Region
    and the principal as the row gives them, as AMP's alert manager page lists for its opt-in Regions:

        Region name            Region        Regional service principal
        Africa (Cape Town)     af-south-1    af-south-1.aps.amazonaws.com

    A row with cells but not one per column, or whose principal is no host name naming its Region, fails the fetch: the
    table's layout changed. The principal's DNS suffix is left to the generator, which knows each Region's partition."""
    found = []
    for table in TABLE_RE.finditer(page):
        headers = [_text(cell).strip() for cell in HEADER_CELL_RE.findall(table.group("table"))]
        if REGION_COLUMN not in headers or REGIONAL_PRINCIPAL_COLUMN not in headers:
            continue
        region_at, principal_at = headers.index(REGION_COLUMN), headers.index(REGIONAL_PRINCIPAL_COLUMN)
        for row in ROW_RE.finditer(table.group("table")):
            cells = [_text(cell).strip() for cell in CELL_RE.findall(row.group("row"))]
            if not cells:
                continue
            if len(cells) != len(headers):
                raise ValueError(f"{url} gives a row of {len(cells)} cells in a table of Regional service principals "
                                 f"with {len(headers)} columns: the table's layout changed")
            region, principal = cells[region_at], cells[principal_at]
            if not REGION_ID_RE.match(region) or not REGIONAL_PRINCIPAL_RE.match(principal) \
                    or region not in principal.split("."):
                raise ValueError(f"{url} gives {principal!r} as the Regional service principal of {region!r}, no "
                                 f"host name naming its Region: the table's layout changed")
            found.append({"page": url, "region": region, "principal": principal})
    return found


def read_opt_in_principal_formats(url: str, page: str) -> list[dict]:
    """The form the page gives the principal a service acts as from an opt-in Region, with the label standing for the
    Region as the page spells it, as the Amazon Redshift management guide does for audit logging: "in the format
    redshift.region.amazonaws.com". A form with no such label, or more than one, fails the fetch: the page's wording
    changed."""
    found = []
    for match in OPT_IN_FORMAT_RE.finditer(re.sub(r"\s+", " ", _text(page))):
        if match.group("format").split(".").count(REGION_PLACEHOLDER) != 1:
            raise ValueError(f"{url} gives {match.group('format')!r} as the form of an opt-in Region's service "
                             f"principal, which holds no one label for the Region: the page's wording changed")
        found.append({"page": url, "format": match.group("format")})
    return found


def read_guide_role_policies(service: str, name: str, url: str, page: str) -> list[dict]:
    """Each statement naming no principal of a page saying in one sentence that the service, called `name`, uses an IAM
    role, with that sentence, the first; none for a page that says no such thing."""
    said = next((sentence for paragraph in PARAGRAPH_RE.finditer(page)
                 for sentence in re.split(r"(?<=\.) ", " ".join(_text(paragraph.group("text")).split()))
                 if "IAM role" in sentence and name in sentence), None)
    if said is None:
        return []
    return [dict(_entry(url, service, statement), sentence=said)
            for statement in _page_statements(url, page, strict=False) if "Principal" not in statement]


def role_guide_urls(fetch) -> dict[str, list[str]]:
    """Every page the table of contents of each guide of `ROLE_GUIDES` lists, by its service."""
    from fetch_sns_source_keys import guide_pages
    return {service: guide_pages(fetch(guide + "toc-contents.json"), guide)
            for service, (guide, _) in ROLE_GUIDES.items()}


def guide_role_policies(fetch) -> list[dict]:
    """The statements of the roles each service of `ROLE_GUIDES` uses, a guide giving none failing the fetch."""
    found = []
    for service, urls in role_guide_urls(fetch).items():
        guide, name = ROLE_GUIDES[service]
        given = [policy for url in urls for policy in read_guide_role_policies(service, name, url, fetch(url))]
        if not given:
            raise ValueError(f"no page of {guide} gives the policy of a role {name} uses: the guide's layout changed")
        found += given
    return found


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
            "pages": list(PAGES) + [guide + "toc-contents.json" for guide in GUIDES] + [TOPIC_KEYS_PAGE]
                     + [guide + "toc-contents.json" for guide, _ in ROLE_GUIDES.values()]
                     + [DELEGATION_PAGE]
                     + [archive + "<page>.md" for archive in ARCHIVES.values()],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every statement of each page's policies allowing a service principal, with the actions and "
                    "resources it names, copied as the page gives them; the statements naming no principal of a page "
                    "letting a service assume a role, as that role's, with the aws:SourceArn its trust names; every "
                    "statement allowing an AWS principal, with its principals, actions, resources and conditions; and "
                    "the Amazon SNS developer guide's statement for AWS services publishing to an encrypted topic, with "
                    "the principals and linked page of each event source its table lists; and each statement "
                    "allowing a service principal in a procedure ending in the operation it prepares, with the "
                    "operation and its conditions, one a step announces but no longer shows read from the page's "
                    "archived source; and each value "
                    "a page spells in the account field of an ARN that is no account ID, with the first ARN "
                    "spelling it; and each row of a page's table of Regional service principals, with its Region and "
                    "principal; and the form a page gives the principal a service acts as from an opt-in Region; "
                    "and each statement naming no principal of a guide's page saying its service uses an IAM role, "
                    "with the sentence saying so; "
                    "and the policy and the trust the page of a service taking a chain of roles gives "
                    "the two roles of a hop, with how many roles each page of its guides says one takes and the "
                    "sentence on whose role is attached to a cluster; and the IAM User Guide's sentence on the "
                    "partition a role of another account is assumed within.",
        },
        "grants": grants,
        "rolePolicies": [policy for url in urls for policy in read_role_policies(url, fetch(url))],
        "awsPrincipalGrants": [grant for url in urls for grant in read_aws_principal_grants(url, fetch(url))],
        "topicKeys": read_topic_keys(fetch(TOPIC_KEYS_PAGE), fetch),
        "operationGrants": [grant for url in urls if any(url.startswith(guide) for guide in GUIDES)
                            for grant in read_operation_grants(url, fetch(url), fetch)],
        "accountFields": [field for url in urls for field in read_account_fields(url, fetch(url))],
        "regionalPrincipals": regional_principals(urls, fetch),
        "optInPrincipalFormats": opt_in_principal_formats(urls, fetch),
        "guideRolePolicies": guide_role_policies(fetch),
        "roleChains": role_chains(urls, fetch),
        "roleDelegation": {"page": DELEGATION_PAGE, "sentence": _sentence(DELEGATION_PAGE, DELEGATION, fetch)},
    }


def regional_principals(urls: list[str], fetch) -> list[dict]:
    """The rows of every table of Regional service principals on the pages read, a page both listed and found in a
    guide's contents read once; none at all fails the fetch, as AMP's alert manager page gives one."""
    found = [row for url in dict.fromkeys(urls) for row in read_regional_principals(url, fetch(url))]
    if not found:
        raise ValueError("no page read gives a table of Regional service principals: AMP's alert manager page's "
                         "layout changed")
    return found


def opt_in_principal_formats(urls: list[str], fetch) -> list[dict]:
    """The form of every page read that gives an opt-in Region's service principal one, a page read once; none at all
    fails the fetch, as the Amazon Redshift management guide's audit logging page gives one."""
    found = [form for url in dict.fromkeys(urls) for form in read_opt_in_principal_formats(url, fetch(url))]
    if not found:
        raise ValueError("no page read gives the form of an opt-in Region's service principal: the wording of the "
                         "Amazon Redshift management guide's audit logging page changed")
    return found


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """Every page of `PAGES`, every page the guides' tables of contents list, read a few at a time, the SNS page
    on encrypted topics with the pages its table links, every page of the guides of `ROLE_GUIDES`, and the IAM
    User Guide's on access across accounts, by URL."""
    pages = Pages(fetch)
    listed = [url for url in guide_urls(pages) if url not in PAGES]
    listed += [url for urls in role_guide_urls(pages).values() for url in urls]
    with ThreadPoolExecutor(max_workers=4) as workers:
        pages.read.update(zip(listed, workers.map(fetch, listed)))
    build(pages)
    return pages.read


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, fetch_all, FIELDS, fetch, build,
                                "the IAM, SES, SNS, S3, Lambda, Redshift, Amplify and "
                                "CloudWatch Logs guides", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['grants'])} statements, {len(built['rolePolicies'])} role "
                                              f"statements, {len(built['topicKeys']['sources'])} event sources")


if __name__ == "__main__":
    sys.exit(main())
