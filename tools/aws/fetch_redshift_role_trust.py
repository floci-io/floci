#!/usr/bin/env python3
"""Vendor what an IAM role's trust policy is read with when Amazon Redshift assumes it into
src/main/resources/aws/redshift-role-trust.json, which RedshiftRoleCaller reads, from the Amazon Redshift Management
Guide:

- "Restricting access to IAM roles" gives the external ID a database user's statement assumes a role with, the ARN of
  the user, in one format for a cluster and one for a serverless workgroup:

      https://docs.aws.amazon.com/redshift/latest/mgmt/authorizing-redshift-service-database-users.html

- "Restricting an IAM role to an AWS Region" gives the service principal that names a Region:

      https://docs.aws.amazon.com/redshift/latest/mgmt/authorizing-redshift-service-regions.html

- "Cross-service confused deputy prevention" prints the trust policy of a role for a cluster and of one for a
  workgroup, whose aws:SourceArn says which the principal beside it is for:

      https://docs.aws.amazon.com/redshift/latest/mgmt/redshift-iam-authentication-access-control.html

- The serverless page on other services names both principals a role for a workgroup trusts:

      https://docs.aws.amazon.com/redshift/latest/mgmt/serverless-security-other-services.html

And every page the tables of contents of the Management Guide and of the Database Developer Guide list says, here and
there, what a role Amazon Redshift calls another service with must be allowed: "Configuring the authorization parameter
for Lambda UDFs" names the command, then the permission:

    The CREATE EXTERNAL FUNCTION command requires authorization to invoke Lambda functions in AWS Lambda.

    Create your own custom policy to attach to your IAM role with the lambda:InvokeFunction permission of either all
    resources or a particular Lambda function with the ARN of that function.

    https://docs.aws.amazon.com/redshift/latest/dg/udf-creating-a-lambda-sql-udf.html

Neither guide says it of a model making remote inference with a SageMaker AI endpoint. AWS's Big Data Blog does, in
walking through such a model: the policy the default role needs, right before the CREATE MODEL statement run with it.

    Make sure you have the following AWS Identity and Access Management (IAM) policy added to the default IAM role.

    {"Statement": [{"Action": "sagemaker:InvokeEndpoint", "Effect": "Allow",
                    "Resource": "arn:aws:sagemaker:<region>:<AccountNumber>:endpoint/<endpointname>", ...}]}

    CREATE MODEL meta_llama_3_8b_instruct FUNCTION meta_llama_3_8b_instruct(super) RETURNS SUPER
    SAGEMAKER '<endpointname>' IAM_ROLE default;

    https://aws.amazon.com/blogs/big-data/enrich-standardize-and-translate-streaming-data-in-amazon-redshift-with-generative-ai/

Every paragraph of those pages naming an action in code is copied as it stands (`statements`), with its page, the
section it is under and the actions it names, so what the guides say of an action is vendored whether or not a reading
takes it yet. Each paragraph giving a role's permission in the wording above is read with the action, the resource it
names and the command the last paragraph before it on its page says requires the authorization (`commandRoles`); one
starting so in any other wording, or with no such command before it, is refused, and so are guides saying it nowhere.
Every policy of the post followed by the SQL statement run with the role is read the same way, each action a statement
of it allows with that statement's resource and the command of the SQL statement; a post giving none is refused.

A format is copied with each value the page marks as replaceable written ${value}. A page that no longer gives what is
read of it is refused. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_redshift_role_trust.py           # rewrite the vendored file from the guide
    python3 tools/aws/fetch_redshift_role_trust.py --verify  # online: the file still says what the guide does
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url, text
from fetch_bedrock_reranking_permissions import Pages
from fetch_secretsmanager_required_permissions import body
from fetch_sns_source_keys import code_text, guide_pages

GUIDE = "https://docs.aws.amazon.com/redshift/latest/mgmt/"
USERS = GUIDE + "authorizing-redshift-service-database-users.html"
REGIONS = GUIDE + "authorizing-redshift-service-regions.html"
CONFUSED_DEPUTY = GUIDE + "redshift-iam-authentication-access-control.html"
SERVERLESS = GUIDE + "serverless-security-other-services.html"
PAGES = (USERS, REGIONS, CONFUSED_DEPUTY, SERVERLESS)
DEVELOPER_GUIDE = "https://docs.aws.amazon.com/redshift/latest/dg/"
TOCS = {GUIDE: GUIDE + "toc-contents.json", DEVELOPER_GUIDE: DEVELOPER_GUIDE + "toc-contents.json"}
# AWS's posts walking through a command the guides give no role's permission for.
POSTS = ("https://aws.amazon.com/blogs/big-data/"
         "enrich-standardize-and-translate-streaming-data-in-amazon-redshift-with-generative-ai/",)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "src/main/resources/aws/redshift-role-trust.json"
FIELDS = ("action", "externalIdMember", "regionalPrincipal", "callers", "statements", "commandRoles")

CODE_BLOCK_RE = re.compile(r"<pre\b[^>]*>(.*?)</pre>", re.S)
PARAGRAPH_RE = re.compile(r"<p>(.*?)</p>", re.S)
REPLACEABLE_RE = re.compile(r'<code class="replaceable">(.*?)</code>', re.S)
USER_ARN_RE = re.compile(r"The ARN for a database user is in the format: (\S+?)\.?$")
SERVERLESS_USER_ARN_RE = re.compile(r"^For Amazon Redshift Serverless use the following ARN format\. (\S+?)\.?$")
REGIONAL_RE = re.compile(r"Each region in the Service list must be in the following format: (\S+?)\.?$")
BOTH_PRINCIPALS_RE = re.compile(r"make sure that it contains (\S+) and (\S+) as principal service names")
# A heading a section of a guide's page is named by, any paragraph, and an action in code.
SECTION_RE = re.compile(r'<h[1-6]\b[^>]*\bid="(?P<id>[^"]+)"[^>]*>(?P<title>.*?)</h[1-6]>', re.S)
ANY_PARAGRAPH_RE = re.compile(r"<p\b[^>]*>(?P<paragraph>.*?)</p>", re.S)
CODE_ACTION_RE = re.compile(r"<code\b[^>]*>\s*(?P<action>[a-z0-9-]+:[A-Z][A-Za-z0-9]+)\s*</code>")
# The paragraph naming the command a role's authorization is for, and the one giving the role's permission.
COMMAND_RE = re.compile(r"^The (?P<command>[A-Z]+(?: [A-Z]+)*) command requires authorization to invoke ")
# A post's own content, an element a lead sentence opens with, and the command a SQL statement run with a role runs.
ARTICLE_RE = re.compile(r"<article\b.*?</article>", re.S)
OPENS_RE = re.compile(r"<(?:li|p)\b")
HEADING_RE = re.compile(r"<h[1-6]\b[^>]*>(?P<title>.*?)</h[1-6]>", re.S)
SQL_COMMAND_RE = re.compile(r"^(?P<command>[A-Z]+(?: [A-Z]+)*) ")
ROLE_CLAUSE_RE = re.compile(r"\bIAM_ROLE\b")
ROLE_PERMISSION_START = "Create your own custom policy to attach to your IAM role with the "
ROLE_PERMISSION_RE = re.compile(r"^Create your own custom policy to attach to your IAM role with the "
                                r"(?P<action>[a-z0-9-]+:[A-Z][A-Za-z0-9]+) permission of either all resources or a "
                                r"particular (?P<resource>[A-Z][A-Za-z]*(?: [a-z]+)*) with the ARN of that [a-z]+\.")


def only(url: str, found: list, what: str):
    """The one thing a page was read for; refused when it gives none, or several that differ."""
    if not found or any(other != found[0] for other in found[1:]):
        raise ValueError(f"{url} gives {len(found)} of {what}, not one: its layout changed")
    return found[0]


def marked(markup: str) -> str:
    """A page's markup with each value it marks as replaceable written ${value}."""
    return REPLACEABLE_RE.sub(lambda value: "${" + text(value.group(1)) + "}", markup)


def formats(page: str) -> list[str]:
    """Each paragraph of a page as its text reads, a value the page marks as replaceable written ${value}."""
    return [text(marked(paragraph)
                 # A code element inside a word would leave a space where its markup was.
                 .replace('<code class="code">', "").replace("</code>", ""))
            for paragraph in PARAGRAPH_RE.findall(page)]


def format_in(url: str, page: str, pattern: re.Pattern, what: str) -> str:
    given = only(url, [found.group(1) for found in map(pattern.search, formats(page)) if found], what)
    if "${" not in given:
        raise ValueError(f"{url} gives {what} as {given}, which marks nothing as replaceable: its markup changed")
    return given


def statements(page: str) -> list[dict]:
    """The statements of each code block of a page that is a policy."""
    found = []
    for block in CODE_BLOCK_RE.findall(page):
        try:
            document = json.loads(code_text(block))
        except json.JSONDecodeError:
            continue
        given = document.get("Statement") if isinstance(document, dict) else None
        found.extend([given] if isinstance(given, dict) else given or [])
    return found


def conditions(statement: dict) -> dict[str, object]:
    """The condition keys of a statement with their values, its operators aside."""
    return {key: value for keys in (statement.get("Condition") or {}).values() for key, value in keys.items()}


def source_principals(page: str) -> dict[str, str]:
    """The service principal of each policy with an aws:SourceArn, by the service of that ARN."""
    found: dict[str, set[str]] = {}
    for statement in statements(page):
        source = conditions(statement).get("aws:SourceArn")
        if source is not None:
            found.setdefault(source.split(":")[2], set()).add(statement["Principal"]["Service"])
    if len(found) != 2 or any(len(principals) != 1 for principals in found.values()):
        raise ValueError(f"{CONFUSED_DEPUTY} gives the source ARNs {found}, not one principal for a cluster and one "
                         "for a workgroup: its layout changed")
    return {service: next(iter(principals)) for service, principals in found.items()}


def external_id_member(page: str) -> str:
    """The request member the condition key of the external ID holds: the key's name after its service prefix."""
    keys = [key for statement in statements(page) for key, value in conditions(statement).items()
            if all(":dbuser:" in arn for arn in (value if isinstance(value, list) else [value]))]
    return only(USERS, keys, "the condition key holding a database user's ARN").split(":", 1)[1]


def guide_statements(guide: dict[str, str]) -> list[dict]:
    """Every paragraph of the guides' pages naming an action in code, as it stands, with its page, the id and title of
    the section it is under, and the actions it names in their order, each once."""
    found = []
    for url, page in guide.items():
        content = body(page)
        sections = list(SECTION_RE.finditer(content))
        for paragraph in ANY_PARAGRAPH_RE.finditer(content):
            actions = list(dict.fromkeys(code.group("action")
                                         for code in CODE_ACTION_RE.finditer(paragraph.group("paragraph"))))
            if actions:
                under = [section for section in sections if section.start() < paragraph.start()]
                found.append({"page": url, "section": under[-1].group("id") if under else None,
                              "title": text(under[-1].group("title")) if under else None,
                              "text": text(paragraph.group("paragraph")), "actions": actions})
    if not found:
        raise ValueError(f"no page of {sorted(TOCS.values())} names an action in code: their layout changed")
    return found


def command_roles(guide: dict[str, str]) -> list[dict]:
    """Each paragraph of the guides giving the permission a role's policy needs for a command, with its page, the
    command the last paragraph before it on the page names, the action and the resource it names."""
    found = []
    for url, page in guide.items():
        command = None
        for paragraph in ANY_PARAGRAPH_RE.finditer(body(page)):
            said = text(paragraph.group("paragraph"))
            named = COMMAND_RE.match(said)
            if named is not None:
                command = (named.group("command"), said)
            if not said.startswith(ROLE_PERMISSION_START):
                continue
            matched = ROLE_PERMISSION_RE.match(said)
            if matched is None or command is None:
                raise ValueError(f"{url} gives a role's permission in a wording it did not use, or for no command "
                                 f"before it, {said!r}: its wording changed")
            found.append({"page": url, "command": command[0], "commandText": command[1], "text": said,
                          "action": matched.group("action"), "resource": matched.group("resource")})
    if not found:
        raise ValueError(f"no page of {sorted(TOCS.values())} gives the permission a role needs for a command: their "
                         f"wording changed")
    return found


def post_command_roles(posts: dict[str, str]) -> list[dict]:
    """Each action a policy of AWS's posts allows, where the next code block of the post is a SQL statement run with
    the role: the post, the heading it is under, the command the statement runs and the statement as it stands, the
    text leading into the policy, the action and the resource of the policy's statement allowing it."""
    found = []
    for url, page in posts.items():
        article = only(url, ARTICLE_RE.findall(page), "the post's article")
        blocks = list(CODE_BLOCK_RE.finditer(article))
        for block, after in zip(blocks, blocks[1:]):
            try:
                document = json.loads(code_text(block.group(1)))
            except json.JSONDecodeError:
                continue
            sql = code_text(after.group(1))
            command = SQL_COMMAND_RE.match(sql)
            given = document.get("Statement") if isinstance(document, dict) else None
            if command is None or ROLE_CLAUSE_RE.search(sql) is None or given is None:
                continue
            before = article[:block.start()]
            opened = [element.start() for element in OPENS_RE.finditer(before)]
            headings = list(HEADING_RE.finditer(before))
            for statement in [given] if isinstance(given, dict) else given:
                if statement.get("Effect") != "Allow":
                    continue
                actions = statement.get("Action")
                for action in [actions] if isinstance(actions, str) else actions or []:
                    found.append({"page": url, "title": text(headings[-1].group("title")) if headings else None,
                                  "command": command.group("command"), "commandText": sql,
                                  "text": text(before[opened[-1]:]) if opened else None, "action": action,
                                  "resource": statement.get("Resource")})
    if not found:
        raise ValueError(f"no post of {list(posts)} gives a policy before the SQL statement run with its role: their "
                         f"layout changed")
    return found


def guide(fetch) -> dict[str, str]:
    """Every page the two guides' tables of contents list, by URL."""
    return {url: fetch(url) for root, toc in TOCS.items() for url in guide_pages(fetch(toc), root)}


def build(fetch) -> dict:
    pages = {url: fetch(url) for url in PAGES}
    guides = guide(fetch)
    posts = {url: fetch(url) for url in POSTS}
    principals = source_principals(pages[CONFUSED_DEPUTY])
    both = only(SERVERLESS, [set(found.groups()) for found in BOTH_PRINCIPALS_RE.finditer(text(pages[SERVERLESS]))],
                "the principals a role for a workgroup trusts")
    if both != set(principals.values()):
        raise ValueError(f"{SERVERLESS} names the principals {sorted(both)}, {CONFUSED_DEPUTY} "
                         f"{sorted(principals.values())}")
    user_arns = {
        False: format_in(USERS, pages[USERS], USER_ARN_RE, "a database user's ARN"),
        True: format_in(USERS, pages[USERS], SERVERLESS_USER_ARN_RE, "a serverless database user's ARN"),
    }
    callers = {}
    for service, principal in sorted(principals.items()):
        # The database user's ARN is always one of Amazon Redshift's: the service it does not name is Serverless.
        serverless = service != user_arns[False].split(":")[2]
        callers[service] = {"principals": sorted(both) if serverless else [principal],
                            "externalId": user_arns[serverless]}
    actions = [statement["Action"] for url in (USERS, REGIONS, CONFUSED_DEPUTY) for statement in statements(pages[url])
               if "Service" in (statement.get("Principal") or {})]
    return {
        "_source": {
            "pages": [*PAGES, *TOCS.values(), *POSTS],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What Amazon Redshift assumes an IAM role with, from its Management Guide: the action its trust "
                    "policies allow, the request member holding the external ID, the service principal naming a "
                    "Region, and, by the service of the cluster's or the workgroup's ARN, the principals a role for "
                    "it trusts and the ARN of a database user its external ID is; and every paragraph of every page "
                    "the Management Guide's and the Database Developer Guide's tables of contents list that names an "
                    "action in code, copied as it stands with its page, section and actions; and each paragraph "
                    "giving the permission a role needs for a command, with the command, the action and the "
                    "resource it names; and each action a policy of AWS's posts allows before the SQL statement run "
                    "with the role, with the command of the statement and the resource of the policy.",
        },
        "action": only(GUIDE, actions, "the action of its trust policies"),
        "externalIdMember": external_id_member(pages[USERS]),
        "regionalPrincipal": format_in(REGIONS, pages[REGIONS], REGIONAL_RE, "the principal of a Region"),
        "callers": callers,
        "statements": guide_statements(guides),
        "commandRoles": command_roles(guides) + post_command_roles(posts),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The Management Guide's pages read by name, the two guides' tables of contents and every page they list, and
    AWS's posts, by URL."""
    pages = Pages(fetch)
    build(pages)
    return pages.read


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, fetch_all, FIELDS, fetch, build,
                                "the Amazon Redshift Management Guide and Database Developer Guide, and AWS's posts",
                                None,
                                lambda built: ", ".join(sorted(built["callers"])))


if __name__ == "__main__":
    sys.exit(main())
