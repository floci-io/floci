#!/usr/bin/env python3
"""Vendor what the ElastiCache, MemoryDB, RDS and Aurora DSQL guides say an IAM authentication token needs to connect
into tools/aws/sources/iam-auth-token-permissions.json, a source of the IAM tables.

A cache, cluster or database user whose authentication mode is IAM signs in with a short-lived token instead of a
password: a SigV4 presigned request its client builds from its credentials and hands over where the password goes (the
Valkey or Redis OSS AUTH or HELLO command, the MySQL or PostgreSQL login). The connection is no operation of botocore's,
and the Service Reference lists its action as a permission only. Each guide's page on IAM authentication says what the
connection is checked for, in places this script copies as they stand:

- The sentence naming the action and what it is granted on, in one of the wordings the guides use:

      The IAM identity needs an associated policy to grant the elasticache:Connect action to the ElastiCache cache and
      ElastiCache user.

      Action - Specify rds-db:connect to allow connections to the DB instance.

      Use dsql:DbConnect if you're using a custom database role.

- The sentences naming another action for a database role of its own, where the page names one:

      Use dsql:DbConnectAdmin if you're using the admin role.

- The page's example identity policies, whose statements grant those actions on resources by ARN.

- The sentences listing the global condition keys a token connection to each kind of resource carries, where the
  guide lists them (the MemoryDB and RDS guides list none):

      When using IAM authentication with replication groups, aws:SourceIp and aws:ResourceTag/%s (from associated
      replication groups and users) are supported.

  Aurora DSQL's guide gives them on its page on the cluster's resource-based policy, which "AWS evaluates" "when
  someone tries to connect to your Aurora DSQL cluster": "Use condition keys like aws:SourceVpc and aws:SourceIp to
  control network access".

      https://docs.aws.amazon.com/AmazonElastiCache/latest/dg/auth-iam.html
      https://docs.aws.amazon.com/memorydb/latest/devguide/auth-iam.html
      https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/UsingWithRDS.IAMDBAuth.IAMPolicy.html
      https://docs.aws.amazon.com/aurora-dsql/latest/userguide/authentication-authorization.html
      https://docs.aws.amazon.com/aurora-dsql/latest/userguide/resource-based-policies.html

A page, a sentence or an example whose layout changed is refused rather than read short, so a refresh never drops a
check. Nothing in the output is written by hand: tools/aws/regen_iam_authorized_actions.py reads each page's actions
against the Service Reference's actions of its namespace, its examples' resources against the ARN formats of the
resource types the reference lists for those actions, and the resources each condition-key sentence names against the
names of those types.

Run from anywhere in the repo:
    python3 tools/aws/fetch_iam_auth_token_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_iam_auth_token_permissions.py --verify  # online: the file still says it
"""
from __future__ import annotations

import html
import json
import re
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources

# Each namespace whose guide says what its IAM authentication tokens need, with that guide's page.
PAGES = {
    "dsql": "https://docs.aws.amazon.com/aurora-dsql/latest/userguide/authentication-authorization.html",
    "elasticache": "https://docs.aws.amazon.com/AmazonElastiCache/latest/dg/auth-iam.html",
    "memorydb": "https://docs.aws.amazon.com/memorydb/latest/devguide/auth-iam.html",
    "rds-db": "https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/UsingWithRDS.IAMDBAuth.IAMPolicy.html",
}
# Each namespace whose guide lists the condition keys of a token connection on a page of the resource's own policy.
POLICY_PAGES = {
    "dsql": "https://docs.aws.amazon.com/aurora-dsql/latest/userguide/resource-based-policies.html",
}
SOURCES = tuple(PAGES.values()) + tuple(POLICY_PAGES.values())
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/iam-auth-token-permissions.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
# What the pages say, the fields a refresh compares; the date it was read on is no change.
FIELDS = ("namespaces",)

ACTION = r"(?P<action>[a-z0-9-]+:[A-Za-z]+)"
# The wording a guide names the action of a token connection as a custom database role in, which leaves a role of
# the guide's own to a sentence ROLE_RE reads.
CUSTOM_ROLE_RE = re.compile(rf"Use {ACTION} if you(?:'|\u2019)re using a custom database role\.")
# The wordings a guide names the action of a token connection in.
GRANT_RES = (
    re.compile(rf"The IAM identity needs an associated policy to grant the {ACTION} action to the "
               r"(?P<resources>[A-Za-z]+(?: [A-Za-z]+)* and [A-Za-z]+(?: [A-Za-z]+)*)\."),
    re.compile(rf"Action \u2013 Specify {ACTION} to allow connections to the (?P<resources>[A-Za-z]+(?: [A-Za-z]+)*)\."),
    CUSTOM_ROLE_RE,
)
# The wording a guide names the action of a token connection for a database role of its own in.
ROLE_RE = re.compile(rf"Use {ACTION} if you(?:'|\u2019)re using the (?P<role>[a-z][a-z0-9_]*) role\.")
EXAMPLE_RE = re.compile(r'<pre class="programlisting"[^>]*>(?P<example>.*?)</pre>', re.S)
# The sentences listing the global condition keys a token connection to a kind of resource carries, after the one
# introducing them.
CONTEXT_INTRO = "IAM authentication supports the following global condition context keys"
CONTEXT_LEAD = "When using IAM authentication with "
CONTEXT_RE = re.compile(r"When using IAM authentication with (?P<resources>[^,]+), (?P<keys>.+) \(from associated "
                        r"[^)]+\) are supported\.")
KEY = r"aws:[A-Za-z]+(?:/%s)?"
KEYS_RE = re.compile(rf"{KEY}(?:(?:,| and|, and) {KEY})*")
# A resource-based policy page's sentence saying what the policy is evaluated for, and its sentence listing the keys
# that control network access.
POLICY_CONNECT_RE = re.compile(r"When someone tries to connect to your Aurora DSQL (?P<resources>[a-z]+), AWS "
                               r"evaluates your resource-based policy as part of the authorization context")
POLICY_KEYS_RE = re.compile(r"Network-based access control \u2014 Restrict access based on the VPC or IP address that "
                            r"requests originate from, or block public internet access entirely\. Use condition keys "
                            r"like (?P<keys>.+) to control network access\.")


def text(fragment: str) -> str:
    """A fragment of the page as text: tags dropped, spaces collapsed and none left before a stop."""
    plain = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()
    return re.sub(r" ([.,])", r"\1", plain)


def paragraphs(page: str) -> list[str]:
    """The page's paragraphs as text."""
    return [text(paragraph) for paragraph in re.findall(r"<p>(.*?)</p>", page, re.S)]


def grant(page: str, namespace: str) -> dict:
    """The sentence naming the action a token connection needs and what it is granted on, with that action."""
    found = [{"sentence": match.group(0), "action": match.group("action")}
             for paragraph in paragraphs(page) for pattern in GRANT_RES for match in pattern.finditer(paragraph)]
    if len(found) != 1:
        raise ValueError(f"{PAGES[namespace]} names the action an IAM authentication token needs in {len(found)} "
                         f"sentences, not one: its wording changed")
    _own(found[0]["action"], namespace)
    return found[0]


def roles(page: str, namespace: str) -> list[dict]:
    """The sentences naming the action a token connection needs for a database role of its own, each with that role
    and action, in the page's order; none where the page names none."""
    found = [{"sentence": match.group(0), "role": match.group("role"), "action": match.group("action")}
             for paragraph in paragraphs(page) for match in ROLE_RE.finditer(paragraph)]
    named = [entry["role"] for entry in found]
    if len(set(named)) != len(named):
        raise ValueError(f"{PAGES[namespace]} names the action of one database role twice: its wording changed")
    for entry in found:
        _own(entry["action"], namespace)
    return found


def _own(action: str, namespace: str) -> None:
    """Refuses an action of another namespace than the page's."""
    if action.split(":", 1)[0] != namespace:
        raise ValueError(f"{PAGES[namespace]} names {action}, which is no {namespace}: action")


def actions_of(statement: dict) -> list[str]:
    """The actions a statement names, one or a list."""
    action = statement.get("Action")
    return [action] if isinstance(action, str) else action if isinstance(action, list) else []


def resources_of(statement: dict) -> list:
    """The resources a statement names, one or a list."""
    resources = statement.get("Resource")
    return [resources] if isinstance(resources, str) else resources if isinstance(resources, list) else []


def statements_of(code: str) -> list[dict] | None:
    """The statements of an example that is a policy or a statement alone, as the page gives them; none for another
    example (a trust policy's, CLI calls, client code)."""
    try:
        example = json.loads(code)
    except json.JSONDecodeError:
        return None
    if not isinstance(example, dict):
        return None
    if "Statement" not in example:
        return [example] if "Effect" in example and "Action" in example else None
    statements = example["Statement"]
    if isinstance(statements, dict):
        statements = [statements]
    return statements if isinstance(statements, list) else None


def example(page: str, namespace: str, actions: list[str]) -> list[dict]:
    """The statements of the page's example identity policies that grant one of `actions`, letter case aside, as the
    page gives them, in the page's order. Each action has to be granted by one of them."""
    found = []
    for match in EXAMPLE_RE.finditer(page):
        code = re.sub(r'<div class="code-btn-container">.*?</div></div>', "", match.group("example"), flags=re.S)
        code = re.sub(r"<!--.*?-->", "", code, flags=re.S)
        statements = statements_of(html.unescape(re.sub(r"<[^>]+>", "", code)))
        found.extend(statement for statement in statements or [] if isinstance(statement, dict)
                     and any(named.lower() == action.lower() for named in actions_of(statement) for action in actions))
    for action in actions:
        if not any(named.lower() == action.lower() for statement in found for named in actions_of(statement)):
            raise ValueError(f"{PAGES[namespace]} gives no example policy granting {action}: its layout changed")
    for statement in found:
        resources = resources_of(statement)
        if statement.get("Effect") != "Allow" or not resources \
                or not all(isinstance(resource, str) and resource.startswith("arn:") for resource in resources):
            raise ValueError(f"{PAGES[namespace]} gives an example granting {actions_of(statement)} that does not "
                             f"allow it on resources by ARN: its layout changed")
    return found


def context_keys(page: str, namespace: str) -> list[dict]:
    """The sentences listing the global condition keys a token connection to each kind of resource carries, each with
    the resources it names and the keys it lists, as they stand; none where the page introduces none."""
    found = []
    introduced = False
    for sentence in paragraphs(page):
        introduced = introduced or CONTEXT_INTRO in sentence
        if not sentence.startswith(CONTEXT_LEAD):
            continue
        match = CONTEXT_RE.fullmatch(sentence)
        if match is None or not KEYS_RE.fullmatch(match.group("keys")):
            raise ValueError(f"{PAGES[namespace]} lists the condition keys of an IAM authentication token connection "
                             f"in a sentence whose wording changed: {sentence}")
        found.append({"sentence": sentence, "resources": match.group("resources"),
                      "keys": re.findall(KEY, match.group("keys"))})
    if introduced and not found:
        raise ValueError(f"{PAGES[namespace]} introduces the condition keys of an IAM authentication token connection "
                         f"but lists them in no sentence this script reads: its wording changed")
    return found


def policy_context_keys(page: str, namespace: str) -> list[dict]:
    """The global condition keys a resource-based policy page lists for network access, with the resource the page
    says a connection to has the policy evaluated, both sentences as they stand."""
    connects = [match for sentence in paragraphs(page) for match in POLICY_CONNECT_RE.finditer(sentence)]
    keys = [match for sentence in paragraphs(page) for match in POLICY_KEYS_RE.finditer(sentence)]
    if len(connects) != 1 or len(keys) != 1 or not KEYS_RE.fullmatch(keys[0].group("keys")):
        raise ValueError(f"{POLICY_PAGES[namespace]} says what a connection has its resource-based policy evaluated "
                         f"for and which keys control network access in sentences whose wording changed")
    return [{"sentence": keys[0].group(0), "resources": connects[0].group("resources"),
             "resourcesSentence": connects[0].group(0), "keys": re.findall(KEY, keys[0].group("keys"))}]


def build(fetch) -> dict:
    entries = []
    for namespace, url in PAGES.items():
        page = fetch(url)
        granted = grant(page, namespace)
        named_roles = roles(page, namespace)
        if CUSTOM_ROLE_RE.fullmatch(granted["sentence"]) and not named_roles:
            raise ValueError(f"{url} names the action of a custom database role and of no role of its own: its "
                             f"wording changed")
        actions = [granted["action"]] + [entry["action"] for entry in named_roles]
        if len(set(actions)) != len(actions):
            raise ValueError(f"{url} names one action for a database role and for every other: its wording changed")
        context = context_keys(page, namespace)
        if namespace in POLICY_PAGES:
            if context:
                raise ValueError(f"{url} and {POLICY_PAGES[namespace]} both list condition keys: read one of them")
            context = policy_context_keys(fetch(POLICY_PAGES[namespace]), namespace)
        entries.append({"namespace": namespace, "page": url, "sentence": granted["sentence"],
                        "action": granted["action"], "roles": named_roles,
                        "example": example(page, namespace, actions), "contextKeys": context})
    return {
        "_source": {
            "pages": list(SOURCES),
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "For each namespace whose users sign in with an IAM authentication token, its guide's sentence "
                    "naming the action the connection needs and what it is granted on, its sentences naming another "
                    "action for a database role of its own, its example identity policies' statements granting those "
                    "actions, and its sentences listing the global condition keys a connection to each kind of "
                    "resource carries, copied as they stand.",
        },
        "namespaces": entries,
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def stale(vendored: dict, fetch=fetch_url) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(fetch), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, SOURCES, FIELDS, fetch, build,
                                "the ElastiCache, MemoryDB, RDS and Aurora DSQL guides",
                                "iam-authorized-actions-sync",
                                lambda built: f"{len(built['namespaces'])} namespaces")


if __name__ == "__main__":
    sys.exit(main())
