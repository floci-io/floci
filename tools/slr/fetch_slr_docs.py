#!/usr/bin/env python3
"""Vendor what AWS's documentation says of each service-linked role into tools/slr/docs.json, the
`docs` source of the service-linked role table.

A service's guide has a page on the service-linked roles it uses. On it AWS states each role's trust in a
sentence naming the role and the service principal that assumes it, and names the AWS managed policy the
role carries in the same section:

    The AWSServiceRoleForAmazonGuardDuty service-linked role trusts the following services to assume
    the role: guardduty.amazonaws.com

    https://docs.aws.amazon.com/guardduty/latest/ug/slr-permissions.html

Application Auto Scaling states its roles as a table of ARNs instead, its "Service-linked role ARN
reference", whose ARNs carry the principal in their path, `aws-service-role/<principal>/<role>`, as
every service-linked role's ARN does, the page warning "Do not try to guess the service principal":

    ECS   arn:aws:iam::012345678910:role/aws-service-role/ecs.application-autoscaling.amazonaws.com/
          AWSServiceRoleForApplicationAutoScaling_ECSService

    https://docs.aws.amazon.com/autoscaling/application/userguide/
    application-auto-scaling-service-linked-roles.html

A page may instead say only that its service creates a role it names, and give the role's ARN in its example
policies, as DynamoDB's global tables page does:

    Amazon DynamoDB automatically creates the AWSServiceRoleForDynamoDBReplication service-linked role (SLR)
    when you create your first global table.

    "Resource": ["arn:aws:iam::123456789012:role/aws-service-role/replication.dynamodb.amazonaws.com/
                 AWSServiceRoleForDynamoDBReplication"]

    https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/globaltables-security.html

The IAM User Guide's table of AWS services that work with IAM links such a page from its "Service-linked
roles" column, but not every one: it says "No" for Amazon Detective, Amazon EventBridge and others whose
guides state roles. And a role's statement is not always on a page named after service-linked roles:
DynamoDB's Contributor Insights role is stated on the guide's "Using IAM" page. So this script reads, in
each guide the table links from any column, every page its table of contents titles or names after IAM,
roles, permissions, security or service-linked roles. It copies each trust statement as it stands, with
the roles and principals it names, and each sentence of the statement's section naming an AWS managed
policy of the service-role path in src/main/resources/iam/managed-policies.yaml, and each role the page says its
service creates and states no trust for, with the one principal the paths of the role's ARNs on the page give it,
code blocks included. A statement's section is
the part of the page under its heading, down to the next heading of its level or above, as a role's policy is
named before its statement as often as after it: Network Flow Monitor states each of its two roles under a
heading of its own, the policy first, and AWS Support names its role's policy under a heading below the one
stating the role. Where
several statements share a heading, as AWS Health's three roles do in one list, each item naming its policy
after its statement, a statement's section runs from it to the next. Nothing in the output is written by hand:
service_linked_roles.py reads it to name the roles no recording or policy document names, and to give a
role the policy its section names.

--verify reads the vendored pages again and fails when one no longer says what the file does. A page
the table of contents gains is found only by fetching again. Fetching again reads the pages the file already
holds too, and refuses to drop one, or a role one states, that AWS no longer serves or states, unless
--allow-dropped says to. Only pages of AWS's documentation are read, redirects included: a page that redirects
off it, as a retired service's do, is one AWS no longer serves.

Run from anywhere in the repo:
    python3 tools/slr/fetch_slr_docs.py           # rewrite the vendored file, reading the guides again
    python3 tools/slr/fetch_slr_docs.py --verify  # online: the vendored pages still say what the file does
    python3 tools/slr/fetch_slr_docs.py --allow-dropped  # rewrite it, dropping what AWS no longer states

make slr-docs-fetch runs the first into a staged file beside the vendored one, and
service_linked_roles.py --adopt-docs makes it the vendored file only once the table builds from it.
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
import urllib.error
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "aws"))
from regen_managed_policies import parse_catalog  # noqa: E402

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/slr/docs.json"
CATALOG = REPO_ROOT / "src/main/resources/iam/managed-policies.yaml"
SERVICE_ROLE_PATH = "/aws-service-role/"
DOCS = "https://docs.aws.amazon.com/"
SERVICES_TABLE = DOCS + "IAM/latest/UserGuide/reference_aws-services-that-work-with-iam.html"
SERVICES_TABLE_COLUMN = "Service-linked roles"
ARN_REFERENCE = DOCS + "autoscaling/application/userguide/application-auto-scaling-service-linked-roles.html"
ARN_REFERENCE_HEADING = "Service-linked role ARN reference"
WORKERS = 4

# A page of a guide's table of contents that may state a role: titled or named after IAM, roles,
# permissions, security or service-linked roles.
CANDIDATE_RE = re.compile(r"service[- ]linked|(?<![a-z])(?:slr|iam|roles?|permissions?|security)(?![a-z])", re.I)

# A role's name, never the prefix of one: AWSServiceRoleForLexV2Bots_ is followed by each bot's own suffix.
ROLE = r"AWSServiceRoleFor[A-Za-z0-9_+=,.@-]*[A-Za-z0-9](?![A-Za-z0-9_])"
PRINCIPAL = r"[a-z0-9][a-z0-9-]*(?:\.[a-z0-9-]+)*\.amazonaws\.com"
PRINCIPALS = rf"(?P<principals>{PRINCIPAL}(?:\s*(?:,|and|,\s*and)?\s*{PRINCIPAL})*)"
# The sentence before a trust statement that names its role by "This role": the statement's lead.
LEAD = r"(?P<lead>(?:[^.\n]|\.(?! ))+)\.\s+"
# The ways AWS words a role's trust. The role is named in the sentence: "The AWSServiceRoleForX service-linked role
# trusts the following services to assume the role: x.amazonaws.com", Amazon ECR's "... trusts the following service
# to assume the role. pullthroughcache.ecr.amazonaws.com", Amazon VPC's "The AWSServiceRoleForVPCTransitGateway role
# trusts the following services ...", "The AWSServiceRoleForCertificateManager SLR trusts the following services ...",
# "... trusts the following entity to assume the role: ...", "The AWSServiceRoleForWAFLogging and
# AWSServiceRoleForWAFRegionalLogging service-linked roles trust the following services (respectively) to assume the
# role: ...", "The AWSServiceRoleForMarketplaceLicenseManagement service-linked role trusts the following service to
# perform actions in License Manager on your behalf: ...", "The AWSServiceRoleForFMS service-linked role trusts the
# service to assume the role fms.amazonaws.com", Amazon GuardDuty's "The AWSServiceRoleForAmazonGuardDuty
# service-linked role trusts the guardduty.amazonaws.com service to assume the role.", Amazon Redshift's "... trusts
# only redshift.amazonaws.com to assume the role.", AWS Network Firewall's "... trusts the
# network-firewall.amazonaws.com service principal to assume the role.", Elastic Load Balancing's
# "AWSServiceRoleForElasticLoadBalancing trusts the elasticloadbalancing.amazonaws.com service to assume the role.",
# AWS KMS's "... service-linked role trusts only mrk.kms.amazonaws.com, only AWS KMS can assume this service-linked
# role.", AWS Health's "AWSServiceRoleForTagsHealth - This role trusts the AWS Health service principal
# (tags.health.amazonaws.com) to assume the role for you.", and AWS App Studio's "The AWSServiceRoleForAppStudio
# service-linked role uses the following trust policy, which only trusts the appstudio-service.amazonaws.com
# service:". Or it is named in the sentence before, the only role that
# one names: AWS Cloud9's "AWS Cloud9 uses the service-linked role named AWSServiceRoleForAWSCloud9. This
# service-linked role trusts the service cloud9.amazonaws.com to assume the role.", Amazon Macie's "... This
# service-linked role trusts the macie.amazonaws.com service to assume the role.", EC2 Image Builder's "... The
# service-linked role trusts the imagebuilder.amazonaws.com service to assume the role.", and Amazon Lex V2's "The
# AWSServiceRoleForLexV2Replication role gives permission to replicate bots in a second region. This role includes a
# trust policy to allow the replication.lexv2.amazonaws.com service to assume the role ..."
TRUST_RES = (
    re.compile(rf"(?P<roles>{ROLE}(?: and {ROLE})?) (?:service-linked roles?|SLR|role) trusts? the following "
               rf"(?:services?|entity)(?P<respectively> \(respectively\))? (?:to assume the role|to perform actions "
               rf"in [^:.]{{1,80}} on your behalf)\s*[:.]?\s*{PRINCIPALS}"),
    re.compile(rf"(?P<roles>{ROLE}) service-linked role trusts the service to assume the role:?\s*{PRINCIPALS}"),
    re.compile(rf"(?P<roles>{ROLE})(?: service-linked role| role)? trusts (?:only )?(?:the )?{PRINCIPALS}"
               rf"(?: service principal| services?)?(?: to assume (?:the|this) role|, only [^,.]{{1,40}} can assume)"),
    re.compile(rf"(?P<roles>{ROLE}) service-linked role uses the following trust policy, which only trusts the "
               rf"{PRINCIPALS} service"),
    re.compile(rf"(?P<roles>{ROLE})\s*[-\u2013\u2014]\s*This role trusts the [A-Za-z ]{{1,60}}\({PRINCIPALS}\) "
               rf"to assume the role"),
    re.compile(rf"{LEAD}(?:This|The) (?:service-linked )?role trusts (?:only )?(?:the )?(?:service )?{PRINCIPALS}"
               rf"(?: service principal| service)? to assume the role"),
    re.compile(rf"{LEAD}This role includes a trust policy to allow the {PRINCIPALS} service to assume the role"),
)
ROLE_RE = re.compile(ROLE)
PRINCIPAL_RE = re.compile(PRINCIPAL)
# A sentence saying a service creates a role it names, stating no principal: the DynamoDB developer guide's global
# tables page, "Amazon DynamoDB automatically creates the AWSServiceRoleForDynamoDBReplication service-linked role (SLR)
# when you create your first global table", and "The Application Auto Scaling service creates a service-linked role
# (SLR) named AWSServiceRoleForApplicationAutoScaling_DynamoDBTable".
CREATED_RE = re.compile(rf"creates (?:the (?P<roles>{ROLE}) service-linked role|a service-linked role(?: \(SLR\))? "
                        rf"named (?P<named>{ROLE}))")
# The path of a service-linked role's ARN, which carries the principal and the role, as the page above gives its role in
# the example policies allowing iam:CreateServiceLinkedRole on arn:aws:iam::123456789012:role/aws-service-role/
# replication.dynamodb.amazonaws.com/AWSServiceRoleForDynamoDBReplication.
ROLE_PATH = rf"role/aws-service-role/(?P<principal>{PRINCIPAL})/(?P<role>{ROLE})"
ROLE_PATH_RE = re.compile(ROLE_PATH)
# A role's ARN in Application Auto Scaling's reference, its account the replaceable 012345678910: the same path.
ARN_RE = re.compile(r"^arn:aws:iam::(?:\d{12}|\{\d{12}\}):" + ROLE_PATH + "$")


# The tags that mark up text within a line, which the page renders with no space of their own.
INLINE_TAG_RE = re.compile(r"(?i)</?(?:a|abbr|b|code|em|i|span|strong|sub|sup)\b[^>]*>")
# Text a reader replaces with their own, as AWS Outposts' role is AWSServiceRoleForOutposts_<OutpostID>, the Outpost's
# ID in place of the replaceable part. It is kept in braces, which no role name holds, so a name with such a part is not
# read as a name.
REPLACEABLE_RE = re.compile(
    r'(?is)<(?P<tag>\w+)\b[^>]*\bclass="[^"]*\breplaceable\b[^"]*"[^>]*>(?P<text>.*?)</(?P=tag)>')


def inline(fragment: str) -> str:
    """A fragment with its replaceable text in braces and its inline tags gone."""
    return INLINE_TAG_RE.sub("", REPLACEABLE_RE.sub(lambda match: "{" + match.group("text") + "}", fragment))


def text(fragment: str) -> str:
    """A fragment of a page as text, as the page renders it: spaces collapsed."""
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", inline(fragment)))).strip()


# Marks the start of a heading in a page's body while it is turned into text, its level after it.
HEADING_MARK = "\x01"
HEADING_MARK_RE = re.compile(HEADING_MARK + "([1-6])")


def prose_lines(page: str) -> list[tuple[str, int]]:
    """A page's body as lines of text, without its code blocks, a trust policy's JSON naming principals too: one
    line to each heading, paragraph, list item and table cell, spaces collapsed within it, each with its heading
    level, 0 for a line that is not a heading."""
    match = re.search(r'<div id="main-col-body">(?P<body>.*)', page, re.S)
    body = re.sub(r"(?s)<(script|style|pre)\b[^>]*>.*?</\1>", " ", match.group("body") if match else page)
    body = re.sub(r"(?i)<br\s*/?>|</(?:h[1-6]|p|li|dt|dd|td|th|tr|div)>", "\n", re.sub(r"\s+", " ", body))
    body = re.sub(r"(?i)<h([1-6])\b[^>]*>", lambda tag: "\n" + HEADING_MARK + tag.group(1), body)
    body = re.sub(r"<[^>]+>", " ", inline(body))
    lines = []
    for line in html.unescape(body).split("\n"):
        mark = HEADING_MARK_RE.search(line)
        line = re.sub(r" +", " ", HEADING_MARK_RE.sub("", line)).strip()
        if line:
            lines.append((line, int(mark.group(1)) if mark else 0))
    return lines


def prose(page: str) -> str:
    """A page's body as text (`prose_lines`)."""
    return "\n".join(line for line, _ in prose_lines(page))


def headings(page: str) -> list[tuple[int, int]]:
    """Where each heading of a page's body starts in its text (`prose`), with its level."""
    found, offset = [], 0
    for line, level in prose_lines(page):
        if level:
            found.append((offset, level))
        offset += len(line) + 1
    return found


def sentence_start(prose_text: str, start: int) -> int:
    """Where the sentence holding the position starts: after the full stop ending the sentence before it, or at
    the start of its line."""
    stop = prose_text.rfind(". ", 0, start)
    return max(stop + 2 if stop >= 0 else 0, prose_text.rfind("\n", 0, start) + 1)


def sentence(prose_text: str, start: int, end: int) -> str:
    """The sentence of the text holding the span, to the next full stop followed by a space, or the end of its
    line."""
    ends = [found for found in (prose_text.find(". ", end) + 1, prose_text.find("\n", end)) if found > 0]
    return prose_text[sentence_start(prose_text, start):min(ends, default=len(prose_text))].strip()


def service_role_policies(catalog: str) -> list[str]:
    """The names of the AWS managed policies of the service-role path, longest first, so that a name holding
    another is matched whole."""
    names = {entry["name"] for entry in parse_catalog(catalog) if entry["path"] == SERVICE_ROLE_PATH}
    return sorted(names, key=lambda name: (-len(name), name))


def policy_re(policies: list[str]) -> re.Pattern:
    return re.compile(r"(?<![A-Za-z0-9_+=,.@-])(?P<policy>" + "|".join(map(re.escape, policies))
                      + r")(?![A-Za-z0-9_+=,.@-]*[A-Za-z0-9_+=@-])")


def roles_of(match: re.Match) -> list[str]:
    """The roles a trust statement names: in its own sentence, or the one role its lead names, none when the lead
    names several."""
    if match.groupdict().get("roles"):
        return ROLE_RE.findall(match.group("roles"))
    named = list(dict.fromkeys(ROLE_RE.findall(match.group("lead"))))
    return named if len(named) == 1 else []


def role_paths(page: str) -> dict[str, set[str]]:
    """Each role the paths of service-linked role ARNs on a page name, its code blocks included, with the principals
    those paths give it. A role name a reader replaces with their own is no name (`REPLACEABLE_RE`)."""
    match = re.search(r'<div id="main-col-body">(?P<body>.*)', page, re.S)
    body = html.unescape(re.sub(r"<[^>]+>", " ", inline(match.group("body") if match else page)))
    paths: dict[str, set[str]] = {}
    for path in ROLE_PATH_RE.finditer(body):
        paths.setdefault(path.group("role"), set()).add(path.group("principal"))
    return paths


def created_statements(page: str, body: str, marks: list[tuple[int, int]], policies: re.Pattern,
                       stated: set[str]) -> list[dict]:
    """Each role a page says its service creates (`CREATED_RE`) and states no trust for, whose principal the path of
    the role's ARN on the page gives (`role_paths`), the one principal every such path gives it: the sentence, the
    role, the principal, the path, and each sentence of the heading's section naming a service-role policy. A role
    whose ARN the page does not give, or gives under two principals, is not read."""
    paths = role_paths(page)
    read = []
    for match in CREATED_RE.finditer(body):
        role = match.group("roles") or match.group("named")
        principals = sorted(paths.get(role, ()))
        if role in stated or len(principals) != 1:
            continue
        stated.add(role)
        under_start, level = max(((start, level) for start, level in marks if start <= match.start()), default=(0, 0))
        under_end = min((start for start, other in marks if start > match.start() and 0 < other <= level),
                        default=len(body))
        named = []
        for policy in policies.finditer(body, under_start, under_end):
            entry = {"policy": policy.group("policy"), "sentence": sentence(body, policy.start(), policy.end())}
            if entry not in named:
                named.append(entry)
        read.append({"sentence": sentence(body, match.start(), match.end()), "roles": [role],
                     "principals": principals, "rolePath": f"role/aws-service-role/{principals[0]}/{role}",
                     "policies": named})
    return read


def statements(page: str, policies: re.Pattern) -> list[dict]:
    """Each trust statement of a page: the sentence as it stands, the roles and principals it names, and each
    sentence of its section naming a service-role policy. A statement's section is the part of the page under its
    heading, down to the next heading of its level or above, or, where several statements share it, the part from
    the statement to the next, the first's from the heading. Then each role the page says its service creates and
    whose ARN it gives, stating no trust for it (`created_statements`)."""
    body = prose(page)
    marks = headings(page)
    found = sorted((match for trust in TRUST_RES for match in trust.finditer(body) if roles_of(match)),
                   key=lambda match: match.start())
    kept: list[re.Match] = []
    for match in found:
        if not kept or match.start() >= kept[-1].end():
            kept.append(match)
    read = []
    for index, match in enumerate(kept):
        under_start, level = max(((start, level) for start, level in marks if start <= match.start()), default=(0, 0))
        under_end = min((start for start, other in marks if start > match.start() and 0 < other <= level),
                        default=len(body))
        shares_before = index > 0 and kept[index - 1].start() >= under_start
        shares_after = index + 1 < len(kept) and kept[index + 1].start() < under_end
        section_start = match.start() if shares_before else under_start
        section_end = kept[index + 1].start() if shares_after else under_end
        named = []
        for policy in policies.finditer(body, section_start, section_end):
            entry = {"policy": policy.group("policy"),
                     "sentence": sentence(body, policy.start(), policy.end())}
            if entry not in named:
                named.append(entry)
        statement = {
            "sentence": re.sub(r"\s+", " ", body[sentence_start(body, match.start()):match.end()]).strip(),
            "roles": roles_of(match),
            "principals": PRINCIPAL_RE.findall(match.group("principals")),
            "policies": named,
        }
        if match.groupdict().get("respectively"):
            statement["respectively"] = True
        read.append(statement)
    stated = {role for statement in read for role in statement["roles"]}
    return read + created_statements(page, body, marks, policies, stated)


def table_rows(table: str) -> list[list[tuple[str, str]]]:
    """Each row of an HTML table, as its cells' text and first link."""
    rows = []
    for row in re.findall(r"(?s)<tr\b[^>]*>(.*?)</tr>", table):
        cells = []
        for cell in re.findall(r"(?s)<t[hd]\b[^>]*>(.*?)</t[hd]>", row):
            link = re.search(r'<a\b[^>]*href="(?P<href>[^"]+)"', cell)
            cells.append((text(cell), html.unescape(link.group("href")) if link else ""))
        rows.append(cells)
    return rows


def linked_pages(page: str) -> list[str]:
    """The pages on docs.aws.amazon.com the IAM User Guide's table of services links, from any column: its
    service-linked roles column's first."""
    for table in re.findall(r"(?s)<table\b.*?</table>", page):
        rows = table_rows(table)
        header = [cell for cell, _ in rows[0]] if rows else []
        if SERVICES_TABLE_COLUMN not in header:
            continue
        column = header.index(SERVICES_TABLE_COLUMN)
        hrefs = [row[column][1] for row in rows[1:] if column < len(row)]
        hrefs += re.findall(r'<a\b[^>]*href="([^"]+)"', table)
        linked = []
        for href in filter(None, hrefs):
            url = urllib.parse.urljoin(SERVICES_TABLE, html.unescape(href)).split("#")[0]
            if url.startswith(DOCS) and url not in linked:
                linked.append(url)
        if linked:
            return linked
    raise ValueError(f"{SERVICES_TABLE} has no table with a {SERVICES_TABLE_COLUMN!r} column linking a page")


def candidate_pages(guide: str, contents: str) -> list[str]:
    """The pages of a guide's table of contents that may state a role; none when the guide serves no table of
    contents as JSON, its linked page then being all that is read of it."""
    try:
        nodes = json.loads(contents).get("contents", [])
    except (ValueError, AttributeError):
        return []
    found = []

    def walk(nodes: list[dict]) -> None:
        for node in nodes:
            href = node.get("href", "").split("#")[0]
            if href and "://" not in href and (CANDIDATE_RE.search(node.get("title", ""))
                                               or CANDIDATE_RE.search(href)):
                url = guide + href
                if url not in found:
                    found.append(url)
            walk(node.get("contents", []))

    walk(nodes)
    return found


def arn_reference(page: str) -> list[dict]:
    """The rows of Application Auto Scaling's service-linked role ARN reference: each service's role ARN, with
    the principal its path names and the role its last part names."""
    heading = re.search(r"(?s)<h2\b[^>]*>\s*" + re.escape(ARN_REFERENCE_HEADING) + r"\s*</h2>(?P<rest>.*)", page)
    if heading is None:
        raise ValueError(f"{ARN_REFERENCE} has no {ARN_REFERENCE_HEADING!r} section")
    table = re.search(r"(?s)<table\b.*?</table>", heading.group("rest"))
    if table is None:
        raise ValueError(f"{ARN_REFERENCE}'s {ARN_REFERENCE_HEADING!r} section has no table")
    rows = []
    for cells in table_rows(table.group(0))[1:]:
        service, arn = cells[0][0], re.sub(r"\s+", "", cells[1][0])
        match = ARN_RE.match(arn)
        if match is None:
            raise ValueError(f"{ARN_REFERENCE}: {service}'s ARN {arn!r} is not a service-linked role's")
        rows.append({"service": service, "arn": arn, "principal": match.group("principal"),
                     "role": match.group("role")})
    if not rows:
        raise ValueError(f"{ARN_REFERENCE}'s {ARN_REFERENCE_HEADING!r} table has no row")
    return rows


def documentation(url: str) -> str:
    """The URL, when it is a page of AWS's documentation; ValueError otherwise."""
    parts = urllib.parse.urlsplit(url)
    if parts.scheme != "https" or parts.netloc != urllib.parse.urlsplit(DOCS).netloc:
        raise ValueError(f"{url} is not a page of AWS's documentation")
    return url


class LeftDocumentation(ValueError):
    """A page that redirects off AWS's documentation, as a retired service's pages do to its product page: AWS's
    documentation no longer serves it."""


class DocumentationRedirects(urllib.request.HTTPRedirectHandler):
    """Follows a redirect only to another page of AWS's documentation. A redirect to it over http is followed over
    https, as AWS's own next hop would be: a moved guide's root answers `https://.../userguide` with
    `http://.../userguide/`, which in turn answers with its https form."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        parts = urllib.parse.urlsplit(newurl)
        if parts.scheme == "http" and parts.netloc == urllib.parse.urlsplit(DOCS).netloc:
            newurl = urllib.parse.urlunsplit(parts._replace(scheme="https"))
        try:
            target = documentation(newurl)
        except ValueError as e:
            raise LeftDocumentation(f"{req.full_url} redirects off AWS's documentation: {e}") from None
        return super().redirect_request(req, fp, code, msg, headers, target)


OPENER = urllib.request.build_opener(DocumentationRedirects)


def fetch_url(url: str) -> str:
    request = urllib.request.Request(documentation(url), headers={"User-Agent": "floci-tools"})
    with OPENER.open(request, timeout=60) as response:
        return response.read().decode("utf-8")


def fetch_many(urls: list[str], fetch) -> dict[str, str | None]:
    """Each page, read once by a few workers; None for one AWS does not serve, or that redirects off its
    documentation."""
    def read(url: str) -> tuple[str, str | None]:
        try:
            return url, fetch(url)
        except LeftDocumentation:
            return url, None
        except urllib.error.HTTPError as e:
            if e.code in (403, 404):
                return url, None
            raise

    with ThreadPoolExecutor(WORKERS) as pool:
        return dict(pool.map(read, urls))


def discover(fetch) -> list[str]:
    """The pages that may state a role: those the IAM User Guide's table of services links, and the candidate
    pages of the guides they are in."""
    linked = linked_pages(fetch(SERVICES_TABLE))
    guides = list(dict.fromkeys(url.rsplit("/", 1)[0] + "/" for url in linked))
    pages = list(linked)
    for guide, contents in fetch_many([guide + "toc-contents.json" for guide in guides], fetch).items():
        if contents is not None:
            pages.extend(page for page in candidate_pages(guide.removesuffix("toc-contents.json"), contents)
                         if page not in pages)
    return pages


def build(pages: dict[str, str | None], arn_page: str, catalog: str) -> dict:
    """The vendored file's content from the pages read: those stating a role, in URL order."""
    policies = policy_re(service_role_policies(catalog))
    stated = {}
    for url in sorted(pages):
        if pages[url] is not None:
            read = statements(pages[url], policies)
            if read:
                stated[url] = read
    return {"pages": stated, "arnReference": {"page": ARN_REFERENCE, "rows": arn_reference(arn_page)}}


def dropped(vendored: dict, built: dict) -> list[str]:
    """The pages the vendored file holds that the new one does not, and the roles a page it keeps no longer
    states, each as `<page>` or `<page>: <role>`."""
    gone = []
    for url, read in sorted(vendored.get("pages", {}).items()):
        if url not in built["pages"]:
            gone.append(url)
            continue
        kept = {role for statement in built["pages"][url] for role in statement["roles"]}
        gone.extend(f"{url}: {role}" for role in sorted({role for statement in read for role in statement["roles"]})
                    if role not in kept)
    return gone


def shown(path: Path) -> str:
    """A path as the repo names it, or as given when it is outside the repo."""
    return str(path.resolve().relative_to(REPO_ROOT)) if path.resolve().is_relative_to(REPO_ROOT) else str(path)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored pages still say what the file does")
    parser.add_argument("--allow-dropped", action="store_true",
                        help="rewrite the file even when it drops a page or role AWS no longer states")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    parser.add_argument("--previous", type=Path, default=None,
                        help="the vendored file a fetch staged elsewhere replaces (default: --output)")
    args = parser.parse_args(argv)
    catalog = CATALOG.read_text(encoding="utf-8")
    previous = args.previous or args.output
    vendored = (json.loads(previous.read_text(encoding="utf-8")) if args.verify or previous.exists()
                else {"pages": {}})
    try:
        if args.verify:
            urls = sorted(vendored["pages"])
        else:
            urls = discover(fetch)
            urls.extend(url for url in sorted(vendored["pages"]) if url not in urls)
        pages = fetch_many(urls, fetch)
        arn_page = fetch(ARN_REFERENCE)
    except (OSError, ValueError) as e:
        print(f"error: could not read AWS's service-linked role documentation ({e})", file=sys.stderr)
        return 2
    built = build(pages, arn_page, catalog)
    if args.verify:
        gone = sorted(url for url in urls if pages[url] is None)
        if gone or {key: vendored[key] for key in built} != built:
            changed = sorted(url for url in set(vendored["pages"]) | set(built["pages"])
                             if vendored["pages"].get(url) != built["pages"].get(url))
            if vendored["arnReference"] != built["arnReference"]:
                changed.append(ARN_REFERENCE)
            print(f"error: {shown(args.output)} no longer says what AWS's documentation does "
                  f"({', '.join(changed)}): run make slr-docs-fetch", file=sys.stderr)
            return 1
        print(f"{shown(args.output)} matches AWS's documentation ({len(urls)} pages)")
        return 0
    gone = dropped(vendored, built)
    if gone and not args.allow_dropped:
        print(f"error: AWS's documentation no longer states what {shown(previous)} holds of "
              f"{', '.join(gone)}: read the pages, then rerun with --allow-dropped to drop them", file=sys.stderr)
        return 1
    built["_source"] = {"table": SERVICES_TABLE,
                        "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d")}
    built = {"_source": built.pop("_source"), **built}
    args.output.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    roles = {role for read in built["pages"].values() for statement in read for role in statement["roles"]}
    print(f"wrote {shown(args.output)} ({len(roles)} roles stated on {len(built['pages'])} pages "
          f"of {len(urls)} read, {len(built['arnReference']['rows'])} ARNs of Application Auto Scaling)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
