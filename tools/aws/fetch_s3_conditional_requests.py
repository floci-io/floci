#!/usr/bin/env python3
"""Vendor what the S3 user guide says a conditional request needs into tools/aws/sources/s3-conditional-requests.json,
a source of the IAM tables.

A write or a delete can carry a precondition S3 checks against the object it replaces or deletes, and checking it may
need a permission beside the operation's own. Neither botocore nor the Service Reference says which; the S3 user
guide's pages on conditional writes and conditional deletes do, each sentence followed by the operations taking the
header it names:

    To perform conditional writes with an HTTP If-Match header you must have the s3:PutObject and s3:GetObject
    permissions.
    You can use the If-Match header with the following APIs: PutObject, CompleteMultipartUpload, CopyObject

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/conditional-writes.html

    To perform conditional deletes with the If-Match header with the ETag value, you must have the s3:DeleteObject and
    s3:GetObject permissions.
    To perform conditional deletes with If-Match:*, you must have s3:DeleteObject permissions.
    You can use the If-Match header with the ETag value for the following APIs: DeleteObject, DeleteObjects

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/conditional-deletes.html

and the deletes page says where a request deleting several objects carries its precondition:

    For conditionally deleting multiple objects using the DeleteObjects operation, you must provide the ETag value in
    the ETag element of the object in the XML request body.

This script copies each such sentence as it stands, with what it names: the header, the value it names it with (the
object's `ETag`, or `*`), the actions, and the operations the page lists for that header and value; and each sentence
naming the element a request carries the precondition in, with its operation. A permission sentence whose header and
value no list of operations follows, or a list no such sentence names, fails rather than being read wrong. Nothing in
the output is written by hand; the generator reads the headers and elements against botocore's members.

Run from anywhere in the repo:
    python3 tools/aws/fetch_s3_conditional_requests.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_s3_conditional_requests.py --verify  # online: the file still says what the pages do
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

WRITES_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/conditional-writes.html"
DELETES_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/conditional-deletes.html"
PAGES = (WRITES_PAGE, DELETES_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/s3-conditional-requests.json"

HEADER = r"If-(?:None-)?Match"
# A permission sentence: the header, the value it is named with (the object's ETag, or `*`), and the actions.
PERMISSION_RE = re.compile(rf"To perform conditional (?:writes|deletes) with (?:the |an )?(?:HTTP )?"
                           rf"(?P<header>{HEADER})(?::(?P<literal>\*)| header(?: with the (?P<etag>ETag) value)?),? "
                           rf"you must have (?:the )?(?P<actions>s3:[A-Za-z]+(?: and s3:[A-Za-z]+)*) permissions?\.")
# The paragraph introducing the operations taking a header (with a value), and the list after it.
OPERATIONS_RE = re.compile(rf'<p>(?P<sentence>You can use the <code class="code">(?P<header>{HEADER})</code> header '
                           rf'(?:with the <code class="code">(?P<value>[^<]+)</code> value )?(?:with|for) the '
                           rf'following APIs:)</p>\s*<div class="itemizedlist">\s*<ul class="itemizedlist">'
                           rf'(?P<items>.*?)</ul>', re.S)
OPERATION_RE = re.compile(r'<a href="[^"]*/API_(?P<operation>[A-Za-z]+)\.html">(?P=operation)</a>')
# Where a request deleting several objects carries its precondition.
ELEMENT_RE = re.compile(r"(?:For conditionally deleting|To conditionally delete) multiple objects using the "
                        r"(?P<operation>[A-Za-z]+) operation, you (?:must|can) provide the (?:ETag value|\*) in the "
                        r"(?P<element>[A-Za-z]+) element of the object in the XML request body\.")


def body(page: str) -> str:
    """The page's main column."""
    match = re.search(r'<div id="main-col-body">(.*?)<div class="prev-next"', page, re.S)
    return re.sub(r"<(script|style).*?</\1>", "", match.group(1) if match else page, flags=re.S)


def text(fragment: str) -> str:
    """A fragment as one line of text, spaces (non-breaking ones too) collapsed and none left before a comma or a
    period that a tag closing there leaves."""
    flat = re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", fragment)).replace(" ", " "))
    return re.sub(r" ([,.])", r"\1", flat).strip()


def conditions(url: str, page: str) -> list[dict]:
    """Each permission sentence of the page, with the operations its header and value are listed for."""
    main = body(page)
    listed: dict[tuple[str, str | None], dict] = {}
    for match in OPERATIONS_RE.finditer(main):
        named = (match.group("header"), match.group("value"))
        operations = [item.group("operation") for item in OPERATION_RE.finditer(match.group("items"))]
        if named in listed or not operations:
            raise ValueError(f"{url} lists the operations taking {named[0]} with {named[1]} twice, or none")
        listed[named] = {"operations": operations, "sentence": text(match.group("sentence"))}
    found = []
    for match in PERMISSION_RE.finditer(text(main)):
        value = match.group("literal") or match.group("etag")
        named = (match.group("header"), value)
        if named not in listed:
            raise ValueError(f"{url} names no operations taking {named[0]} with {named[1]}: {match.group(0)}")
        found.append({"header": named[0], **({"value": value} if value else {}),
                      "actions": match.group("actions").split(" and "), "sentence": match.group(0),
                      "operations": listed.pop(named)["operations"]})
    if listed or not found:
        raise ValueError(f"{url} lists operations for {sorted(listed, key=str)} with no permission sentence, or "
                         f"gives none")
    return found


def elements(page: str) -> list[dict]:
    """Each operation the page says carries its precondition in an element of its body, with the sentences saying it;
    sentences naming two elements for one operation fail."""
    found: dict[str, dict] = {}
    for match in ELEMENT_RE.finditer(text(body(page))):
        entry = found.setdefault(match.group("operation"), {"operation": match.group("operation"),
                                                            "element": match.group("element"), "sentences": []})
        if entry["element"] != match.group("element"):
            raise ValueError(f"{DELETES_PAGE} names two elements for {match.group('operation')}")
        if match.group(0) not in entry["sentences"]:
            entry["sentences"].append(match.group(0))
    if not found:
        raise ValueError(f"{DELETES_PAGE} names no element a request carries its precondition in")
    return [found[operation] for operation in sorted(found)]


def build(pages: dict[str, str]) -> dict:
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each sentence of the pages saying which permissions a conditional request needs, copied as it "
                    "stands, with the header it names, the value it names it with, the actions and the operations "
                    "the page lists for that header and value; and each sentence naming the element of its body a "
                    "request carries its precondition in, with its operation.",
        },
        "conditions": [{"page": url, **condition} for url in PAGES for condition in conditions(url, pages[url])],
        "elements": [{"page": DELETES_PAGE, **element} for element in elements(pages[DELETES_PAGE])],
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def fetch_all(fetch=fetch_url) -> tuple[dict[str, str]]:
    """Each page the file is built from, by its address."""
    return ({url: fetch(url) for url in PAGES},)


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    built = build(pages)
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        pages = fetch_all(fetch)[0]
    except OSError as e:
        print(f"error: could not read the S3 user guide ({e})", file=sys.stderr)
        return 2
    built = build(pages)
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what its pages do: run "
                  f"tools/aws/fetch_s3_conditional_requests.py and then make iam-authorized-actions-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches its pages")
        return 0
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['conditions'])} conditions, "
          f"{len(built['elements'])} elements)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
