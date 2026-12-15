#!/usr/bin/env python3
"""Vendor what the API Gateway Developer Guide says about the tags a resource inherits into
tools/aws/sources/apigateway-tag-inheritance.json, a source of the IAM tables.

API Gateway lets tags be set on a few of its resources only, and says the rest of its V1 API's resources inherit
their parents' tags for attribute-based access control:

    Tags cannot be set directly on other resources. However, in the Amazon API Gateway V1 API, child resources inherit
    the tags that are set on parent resources.

    If a tag is set on a RestApi resource, that tag is inherited by the following child resources of that RestApi for
    Attribute-based access control: Authorizer, Deployment, ...
    If a tag is set on a DomainName, that tag is inherited by any BasePathMapping, ApiMapping, and RoutingRule
    resources under it.
    If a tag is set on a UsagePlan, that tag is inherited by any UsagePlanKey resources under it.

    If a stage receives a tag both ways, the tag that was set directly on the stage takes precedence.

    https://docs.aws.amazon.com/apigateway/latest/developerguide/apigateway-tagging-supported-resources.html

This script copies those sentences as they stand: the rule, each parent the page names with the children it lists,
and the precedence of a resource's own tags. A page that words any of them otherwise, or names no parent, is refused,
so a reworded page fails rather than giving a parent. Nothing in the output is written by hand, and the generator
takes the parents as they stand, for API Gateway alone.

Run from anywhere in the repo:
    python3 tools/aws/fetch_apigateway_tag_inheritance.py           # rewrite the vendored file
    python3 tools/aws/fetch_apigateway_tag_inheritance.py --verify  # online: the file still says what the page does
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

PAGE = "https://docs.aws.amazon.com/apigateway/latest/developerguide/apigateway-tagging-supported-resources.html"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/apigateway-tag-inheritance.json"

RULE = ("Tags cannot be set directly on other resources. However, in the Amazon API Gateway V1 API, child resources "
        "inherit the tags that are set on parent resources.")
# A parent the page names, with its children in the list that follows the sentence, or in the sentence itself.
LISTED_RE = re.compile(r"^If a tag is set on an? (?P<parent>\w+) resource, that tag is inherited by the following "
                       r"child resources of that (?P=parent) for Attribute-based access control:$")
INLINE_RE = re.compile(r"^If a tag is set on an? (?P<parent>\w+), that tag is inherited by any (?P<children>[\w ,]+) "
                       r"resources under it\.$")
CHILD_RE = re.compile(r"^\w+$")
PRECEDENCE = "If a stage receives a tag both ways, the tag that was set directly on the stage takes precedence."


def lines(page: str) -> list[str]:
    """The page's body as lines of text, each list item, paragraph and block on its own, spaces collapsed."""
    body = re.search(r'<div id="main-col-body">(.*?)(?:<div class="prev-next"|$)', page, re.S)
    if body is None:
        raise ValueError(f"{PAGE} has no body: its layout changed")
    marked = re.sub(r"<(?:li|p|div)\b[^>]*>", "\0", body.group(1))
    text = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", "", marked)))
    return [line for line in (raw.strip() for raw in text.split("\0")) if line]


def children_of(listed: str) -> list[str]:
    """The children a sentence lists inline: `BasePathMapping, ApiMapping, and RoutingRule`, or one."""
    names = [name.strip() for name in re.split(r",\s*(?:and\s+)?|\s+and\s+", listed) if name.strip()]
    if not names or not all(CHILD_RE.match(name) for name in names):
        raise ValueError(f"{PAGE} lists '{listed}' as the children of a parent: its wording changed")
    return names


def read_page(page: str) -> dict:
    """The rule, the parents the page names with their children, and the precedence of a resource's own tags."""
    text = lines(page)
    joined = " ".join(text)
    if RULE not in joined:
        raise ValueError(f"{PAGE} no longer says '{RULE}': its wording changed")
    if PRECEDENCE not in joined:
        raise ValueError(f"{PAGE} no longer says '{PRECEDENCE}': its wording changed")
    parents = []
    for at, line in enumerate(text):
        # The line's first sentence: the page runs a note on after the last parent's.
        line = re.split(r"(?<=[.:]) ", line, maxsplit=1)[0]
        listed = LISTED_RE.match(line)
        inline = INLINE_RE.match(line)
        if listed is not None:
            children = []
            for following in text[at + 1:]:
                if not CHILD_RE.match(following):
                    break
                children.append(following)
            if not children:
                raise ValueError(f"{PAGE} lists no children after '{line}': its layout changed")
            parents.append({"type": listed.group("parent"), "sentence": line, "children": children})
        elif inline is not None:
            parents.append({"type": inline.group("parent"), "sentence": line,
                            "children": children_of(inline.group("children"))})
        elif line.startswith("If a tag is set on"):
            raise ValueError(f"{PAGE} says '{line}', in no shape it used: its wording changed")
    if not parents:
        raise ValueError(f"{PAGE} names no parent whose tags its children inherit: its wording changed")
    return {"rule": RULE, "parents": parents, "precedence": PRECEDENCE}


def build(page: str) -> dict:
    return {
        "_source": {
            "pages": [PAGE],
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "The Developer Guide's sentences on the tags API Gateway V1 resources inherit, copied as they "
                    "stand: the rule, each parent it names with the children it lists, and the precedence of a "
                    "resource's own tags.",
        },
        **read_page(page),
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def fetch_all(fetch=fetch_url) -> tuple[str]:
    """The Developer Guide's page on the resources API Gateway tags."""
    return (fetch(PAGE),)


def stale(vendored: dict, page: str) -> bool:
    """Whether the page now gives something other than the vendored file, its date aside."""
    built = build(page)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the page")
    args = parser.parse_args(argv)
    try:
        page, = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read the API Gateway Developer Guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, page):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the API Gateway Developer Guide does: "
                  f"run tools/aws/fetch_apigateway_tag_inheritance.py and then make iam-request-resources-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the API Gateway Developer Guide")
        return 0
    built = build(page)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['parents'])} parents)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
