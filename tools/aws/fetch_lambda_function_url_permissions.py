#!/usr/bin/env python3
"""Vendor what the AWS Lambda developer guide says invoking a function URL needs into
tools/aws/sources/lambda-function-url-permissions.json, a source of the IAM tables.

A function URL is no operation of botocore's: Lambda serves it on an endpoint of its own, and the Service Reference lists
its action, lambda:InvokeFunctionUrl, as a permission only. The guide's "Control access to Lambda function URLs" page says
what an invocation is checked for, once for each auth type a URL takes, in a section this script copies as it stands:

- The paragraph naming the actions an invocation needs, with the actions it names:

      If you choose the AWS_IAM auth type, users who need to invoke your Lambda function URL must have the
      lambda:InvokeFunctionUrl and lambda:InvokeFunction permissions.

      If you choose the NONE auth type, Lambda doesn't use IAM to authenticate requests to your function URL. However,
      your function must have a resource-based policy that allows lambda:InvokeFunctionUrl and lambda:InvokeFunction.

- The section's example resource-based policy, whose statements grant those actions under the condition keys an
  invocation carries ("The lambda:FunctionUrlAuthType condition key value is NONE. This means that the policy statement
  allows access only when your function URL's auth type is also NONE").

      https://docs.aws.amazon.com/lambda/latest/dg/urls-auth.html

The same page's governance section says too which request member carries a key of the URL. It lists the actions that
configure a URL, some setting a parameter of the URL ("lambda:CreateFunctionUrlConfig – Create a function URL and set
its AuthType"), and the condition keys, some describing what the URL has ("lambda:FunctionUrlAuthType – Defines an enum
value describing the auth type that your function URL uses"). A key is copied with the operations that set the member
its words name, joined in camel case as the page writes the member, and both sentences.

A section, a sentence or an example whose layout changed is refused rather than read short, so a refresh never drops a
check. Nothing in the output is written by hand: tools/aws/regen_iam_authorized_actions.py reads the auth types against
the Service Reference's actions and botocore's model of a function URL, and tools/aws/regen_request_condition_keys.py
reads the keys against the Service Reference and botocore's requests.

Run from anywhere in the repo:
    python3 tools/aws/fetch_lambda_function_url_permissions.py           # rewrite the vendored file
    python3 tools/aws/fetch_lambda_function_url_permissions.py --verify  # online: the file still says it
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

PAGE = "https://docs.aws.amazon.com/lambda/latest/dg/urls-auth.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/lambda-function-url-permissions.json"
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))

SECTIONS = ("urls-auth-iam", "urls-auth-none")
SECTION_RE = r'<h2 id="{id}">Using the <code class="code">(?P<auth>[A-Z_]+)</code> auth type</h2>'
# The clause ends where the sentence names the actions, so a list the pattern cannot read whole is no match at all.
REQUIRED_RE = re.compile(r"(?:must have the|must have a resource-based policy that allows) "
                         r"(?P<actions>lambda:[A-Za-z]+(?: and lambda:[A-Za-z]+)*)(?: permissions)?\.")
ACTION_RE = re.compile(r"^lambda:[A-Za-z]+$")
EXAMPLE_RE = re.compile(r'<pre class="programlisting" data-example-id="[^"]*">(?P<example>.*?)</pre>', re.S)
GOVERNANCE_RE = re.compile(r'<h2 id="urls-governance">(?P<body>.*?)(?=<h2 |\Z)', re.S)
LIST_ITEM_RE = re.compile(r'<li class="listitem">\s*<p>(?P<item>.*?)</p>\s*</li>', re.S)
SETS_RE = re.compile(r'^<code class="code">lambda:(?P<operation>[A-Za-z]+)</code> – [^<]* its '
                     r'<code class="code">(?P<member>[A-Za-z]+)</code>\.$')
DESCRIBES_RE = re.compile(r'^<code class="code">(?P<key>lambda:[A-Za-z]+)</code> – Defines an enum value describing the '
                          r'(?P<words>[a-z]+(?: [a-z]+)*) that your function URL uses\.')


def text(fragment: str) -> str:
    """A fragment of the page as text: tags dropped, spaces collapsed and none left before a stop."""
    plain = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment))).strip()
    return re.sub(r" ([.,])", r"\1", plain)


def section(page: str, section_id: str) -> tuple[str, str]:
    """The auth type a section of the page is about, and the section up to the next one."""
    heading = re.search(SECTION_RE.format(id=re.escape(section_id)), page)
    if not heading:
        raise ValueError(f"{PAGE} has no section '{section_id}' naming an auth type: its layout changed")
    end = page.find("<h2 ", heading.end())
    return heading.group("auth"), page[heading.end():end if end >= 0 else len(page)]


def required(body: str, auth_type: str) -> dict:
    """The paragraph of a section naming the actions an invocation needs, with those actions."""
    found = []
    for paragraph in re.findall(r"<p>(.*?)</p>", body, re.S):
        words = text(paragraph)
        match = REQUIRED_RE.search(words)
        if match:
            found.append((words, match.group("actions").split(" and ")))
    if len(found) != 1:
        raise ValueError(f"the {auth_type} section of {PAGE} names the actions an invocation needs in {len(found)} "
                         f"paragraphs, not one: its wording changed")
    paragraph, actions = found[0]
    if not all(ACTION_RE.match(action) for action in actions):
        raise ValueError(f"the {auth_type} section of {PAGE} names {actions}, which are not lambda: actions")
    return {"paragraph": paragraph, "actions": actions}


def example(body: str, auth_type: str) -> list[dict]:
    """The statements of a section's example resource-based policy, as the page gives them."""
    match = EXAMPLE_RE.search(body)
    if not match:
        raise ValueError(f"the {auth_type} section of {PAGE} gives no example policy: its layout changed")
    code = re.sub(r'<div class="code-btn-container">.*?</div></div>', "", match.group("example"), flags=re.S)
    code = re.sub(r"<!--.*?-->", "", code, flags=re.S)
    try:
        policy = json.loads(html.unescape(re.sub(r"<[^>]+>", "", code)))
    except json.JSONDecodeError as e:
        raise ValueError(f"the {auth_type} section of {PAGE} gives an example that is no policy ({e})") from e
    statements = policy.get("Statement") if isinstance(policy, dict) else None
    if not isinstance(statements, list) or not statements \
            or not all(isinstance(statement, dict) and ACTION_RE.match(str(statement.get("Action")))
                       for statement in statements):
        raise ValueError(f"the {auth_type} section of {PAGE} gives an example whose statements do not each name "
                         f"one lambda: action: its layout changed")
    return statements


def keys(page: str) -> list[dict]:
    """Each key the governance section says describes what a URL has, with the operations that set the member its words
    name and the sentences saying so; the words name the member joined in camel case (auth type, AuthType)."""
    governance = GOVERNANCE_RE.search(page)
    if not governance:
        raise ValueError(f"{PAGE} has no governance section: its layout changed")
    items = [re.sub(r"\s+", " ", item).strip() for item in LIST_ITEM_RE.findall(governance.group("body"))]
    setting: dict[str, list[tuple[str, str]]] = {}
    for item in items:
        sets = SETS_RE.match(item)
        if sets:
            setting.setdefault(sets.group("member"), []).append((sets.group("operation"), text(item)))
    found = []
    for item in items:
        describes = DESCRIBES_RE.match(item)
        if not describes:
            continue
        member = "".join(word.capitalize() for word in describes.group("words").split())
        if member not in setting:
            raise ValueError(f"the governance section of {PAGE} gives {describes.group('key')} as the "
                             f"{describes.group('words')} of a URL, which no action it lists sets: its wording changed")
        found.append({"key": describes.group("key"), "operations": [operation for operation, _ in setting[member]],
                      "member": member, "row": text(item), "says": [said for _, said in setting[member]]})
    if not found:
        raise ValueError(f"the governance section of {PAGE} describes no key of a URL that an action sets: its wording "
                         f"changed")
    return found


def build(page: str) -> dict:
    auth_types = []
    for section_id in SECTIONS:
        auth_type, body = section(page, section_id)
        auth_types.append({"authType": auth_type, "required": required(body, auth_type),
                           "example": example(body, auth_type)})
    return {
        "_source": {
            "page": PAGE,
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "For each auth type a function URL takes, the guide's paragraph naming the actions an invocation "
                    "needs and its example resource-based policy's statements, and each key the governance section "
                    "says describes what a URL has, with the operations setting the member its words name, copied as "
                    "they stand.",
        },
        "authTypes": auth_types,
        "keys": keys(page),
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def fetch_all(fetch=fetch_url) -> tuple[str]:
    """The page, as a tuple so callers unpack it as the other fetchers' pages."""
    return (fetch(PAGE),)


def stale(vendored: dict, page: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    built = build(page)
    return vendored.get("authTypes") != built["authTypes"] or vendored.get("keys") != built["keys"] \
        or vendored.get("_source", {}).get("page") != built["_source"]["page"]


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the page")
    args = parser.parse_args(argv)
    try:
        (page,) = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the AWS Lambda developer guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, page):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the AWS Lambda developer guide does: "
                  f"run tools/aws/fetch_lambda_function_url_permissions.py and then make iam-authorized-actions-sync "
                  f"and make request-condition-keys-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the AWS Lambda developer guide")
        return 0
    built = build(page)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['authTypes'])} auth types, {len(built['keys'])} keys)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
