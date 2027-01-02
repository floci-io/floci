#!/usr/bin/env python3
"""Vendor what the Amazon MWAA Serverless User Guide says of IAM into tools/aws/sources/mwaa-serverless-guide.json, a
source of the IAM authorized actions table.

Neither botocore nor the Service Reference says what an EventBridge subscriber's delivery role session is named. The
guide says it, where it tells how to find the runs an EventBridge subscriber started:

    userIdentity.arn is the delivery role, with a session name that starts with AssumedByEventBridge, for example
    arn:aws:sts::111122223333:assumed-role/my-workflow-events-role/AssumedByEventBridge.a1b2c3d4.

    https://docs.aws.amazon.com/mwaa/latest/mwaa-serverless-userguide/workflows-event-driven.html

The guide is read whole, every page its table of contents lists, and this is derived from it:

- `statements`: every paragraph naming an action or condition key in code (`ns:Name`), as it stands, with its page,
  the id and title of the section it is under and what it names, so what the guide says is vendored whether or not a
  reading takes it yet;
- `policies`: every code block holding a JSON policy document, with its page, section and the paragraph before it;
- `deliveryRoleSession`: the paragraph saying what the delivery role's session name starts with, with the name it
  starts with and the example it gives, and the literal part of the example's session name (`prefix`): the guide's
  markup marks each part of the example a reader replaces (`<code class="replaceable">`), so the session name's
  literal part is what the example has before the first of those.

A guide saying what the session name starts with in any other wording, or not once, or giving an example whose
literal part does not start with the name the sentence gives, is refused, so a reworded guide fails rather than
giving a session name. Nothing in the output is written by hand.

Source:
    https://docs.aws.amazon.com/mwaa/latest/mwaa-serverless-userguide/toc-contents.json

Run from anywhere in the repo:
    python3 tools/aws/fetch_mwaa_serverless_guide.py           # rewrite the vendored file
    python3 tools/aws/fetch_mwaa_serverless_guide.py --verify  # online: the file still says what the guide does
"""
from __future__ import annotations

import html
import json
import re
import sys
from collections.abc import Callable
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_bedrock_reranking_permissions import Pages
from fetch_secretsmanager_required_permissions import body, text
from fetch_sns_source_keys import guide_pages
from vendored_sources import fetch_url

GUIDE = "https://docs.aws.amazon.com/mwaa/latest/mwaa-serverless-userguide/"
TOC_PAGE = GUIDE + "toc-contents.json"
REPO_ROOT = Path(__file__).resolve().parents[2]
FETCHER = str(Path(__file__).resolve().relative_to(REPO_ROOT))
OUTPUT = REPO_ROOT / "tools/aws/sources/mwaa-serverless-guide.json"
# What a refresh compares: what is read of the guide, not the date.
FIELDS = ("statements", "policies", "deliveryRoleSession")

SECTION_RE = re.compile(r'<h[1-6]\b[^>]*\bid="(?P<id>[^"]+)"[^>]*>(?P<title>.*?)</h[1-6]>', re.S)
PARAGRAPH_RE = re.compile(r"<p\b[^>]*>(?P<paragraph>(?:(?!</?p\b).)*)</p>", re.S)
# An action or condition key a paragraph names in code: a namespace, a colon and a name.
CODE_NAME_RE = re.compile(r'<code class="code">\s*(?P<name>[a-z][a-z0-9-]*:[A-Za-z][A-Za-z0-9/*_.-]*)\s*</code>')
BLOCK_RE = re.compile(r"<pre\b[^>]*>(?P<block>.*?)</pre>", re.S)
# The copy button a listing opens with, which is no part of its text.
COPY_RE = re.compile(r'<div class="code-btn-container">.*?</div></div>', re.S)
REPLACEABLE_RE = re.compile(r'<code class="replaceable">(?P<part>.*?)</code>', re.S)
# The paragraph saying what the delivery role's session name starts with.
SESSION_RE = re.compile(r"^(?P<field>\S+) is the delivery role, with a session name that starts with (?P<starts>\S+), "
                        r"for example arn:.+\.$")
# The marks a replaceable part of an example is held between while the rest of its markup goes.
OPEN, CLOSE = "\x00", "\x01"


def sections(content: str) -> list[re.Match]:
    return list(SECTION_RE.finditer(content))


def under(found: list[re.Match], position: int) -> dict:
    """The id and title of the section a position of a page's content is under, none before the first heading."""
    before = [section for section in found if section.start() < position]
    return ({"section": before[-1].group("id"), "title": text(before[-1].group("title"))} if before
            else {"section": None, "title": None})


def read_statements(guide: dict[str, str]) -> list[dict]:
    """Every paragraph of the guide's pages naming an action or condition key in code, as it stands, with its page,
    its section and what it names, in its order, each once."""
    found = []
    for url, page in guide.items():
        content = body(page)
        headings = sections(content)
        for paragraph in PARAGRAPH_RE.finditer(content):
            names = list(dict.fromkeys(html.unescape(code.group("name"))
                                       for code in CODE_NAME_RE.finditer(paragraph.group("paragraph"))))
            if names:
                found.append({"page": url, **under(headings, paragraph.start()),
                              "text": text(paragraph.group("paragraph")), "names": names})
    if not found:
        raise ValueError(f"no page {TOC_PAGE} lists names an action or condition key in code: its layout changed")
    return found


def read_policies(guide: dict[str, str]) -> list[dict]:
    """Every code block of the guide's pages holding a JSON policy document, with its page, its section and the
    paragraph before it."""
    found = []
    for url, page in guide.items():
        content = body(page)
        headings = sections(content)
        for block in BLOCK_RE.finditer(content):
            listing = html.unescape(re.sub(r"<[^>]+>", "", COPY_RE.sub("", block.group("block")))).strip()
            try:
                document = json.loads(listing, strict=False)
            except json.JSONDecodeError:
                continue
            if not isinstance(document, dict) or "Statement" not in document:
                continue
            leads = [paragraph for paragraph in PARAGRAPH_RE.finditer(content, 0, block.start())]
            found.append({"page": url, **under(headings, block.start()),
                          "lead": text(leads[-1].group("paragraph")) if leads else None, "document": document})
    return found


def example(paragraph: str) -> tuple[str, str]:
    """The ARN of the example a paragraph gives, as its markup reads, and the literal part of its session name: what
    the last segment of the ARN has before the first part the guide marks a reader replaces."""
    given = paragraph[paragraph.index("for example") + len("for example"):]
    marked = REPLACEABLE_RE.sub(lambda part: OPEN + part.group("part") + CLOSE, given)
    plain = re.sub(r"\s+", "", html.unescape(re.sub(r"<[^>]+>", "", marked))).rstrip(".")
    return plain.replace(OPEN, "").replace(CLOSE, ""), plain.rsplit("/", 1)[-1].split(OPEN, 1)[0]


def read_delivery_role_session(guide: dict[str, str]) -> dict:
    """The paragraph saying what the delivery role's session name starts with, as it stands, with its page, section,
    the name it starts with, the example it gives and the example's literal part."""
    found = []
    for url, page in guide.items():
        content = body(page)
        headings = sections(content)
        for paragraph in PARAGRAPH_RE.finditer(content):
            said = text(paragraph.group("paragraph"))
            matched = SESSION_RE.match(said)
            if matched is not None:
                found.append((url, under(headings, paragraph.start()), said, matched,
                              *example(paragraph.group("paragraph"))))
    if len(found) != 1:
        raise ValueError(f"the pages {TOC_PAGE} lists say what the delivery role's session name starts with "
                         f"{len(found)} times in the wording they used, not once: their wording changed")
    url, section, said, matched, arn, prefix = found[0]
    if not prefix.startswith(matched.group("starts")):
        raise ValueError(f"{url} gives the session name {arn!r}, whose literal part {prefix!r} "
                         f"does not start with {matched.group('starts')!r}: its wording changed")
    return {"page": url, **section, "text": said, "startsWith": matched.group("starts"),
            "example": arn, "prefix": prefix}


def build(read: Callable[[str], str]) -> dict:
    guide = {url: read(url) for url in guide_pages(read(TOC_PAGE), GUIDE)}
    return {
        "_source": {
            "pages": [TOC_PAGE],
            "fetcher": FETCHER,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Every paragraph of every page the Amazon MWAA Serverless User Guide's table of contents lists "
                    "naming an action or condition key in code, as it stands with its page, section and what it "
                    "names; every code block holding a JSON policy document, with its page, section and the "
                    "paragraph before it; and the paragraph saying what the delivery role's session name starts "
                    "with, with the name, the example and the literal part of the example's session name.",
        },
        "statements": read_statements(guide),
        "policies": read_policies(guide),
        "deliveryRoleSession": read_delivery_role_session(guide),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The guide's table of contents and every page it lists, by URL."""
    pages = Pages(fetch)
    build(pages)
    return pages.read


def stale(vendored: dict, fetch: Callable[[str], str] = fetch_url) -> bool:
    """Whether the guide now gives something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(Pages(fetch)), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, fetch_all, FIELDS, fetch, build,
                                "the Amazon MWAA Serverless User Guide", "iam-authorized-actions-sync",
                                lambda built: f"{len(built['statements'])} statements, "
                                              f"{len(built['policies'])} policies")


if __name__ == "__main__":
    sys.exit(main())
