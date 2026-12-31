#!/usr/bin/env python3
"""Vendor what the S3 user guide says a request made through an access point is checked on into
tools/aws/sources/s3-access-points.json, a source of the request resource table.

AWS's Service Reference gives S3's object actions an `accesspointobject` type beside `object`, and its bucket reads an
`accesspoint` type beside `bucket`, and lists `s3:DataAccessPointArn`, `s3:DataAccessPointAccount` and
`s3:AccessPointNetworkOrigin` on those types, without saying when a request is checked on them or what the keys hold.
botocore documents the `Bucket` member of the operations that take an access point in its place. The user guide's
pages on access points say the rest in words:

    For an application or user to be able to access objects through an access point, both the access point and the
    underlying bucket or Amazon FSx file system must permit the request.

    This example shows a string that you can use to match on an access point ARN.

    This example shows a string operator that you can use to match on the account ID of the owner of an access point.

    This example shows a string operator that you can use to match on the network origin, either Internet or VPC.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/access-points-policies.html

    Access point ARNs are similar to bucket ARNs, but they are explicitly typed and encode the access point's AWS
    Region and the AWS account ID of the access point's owner.

    Access point ARNs use the following format: arn:aws:s3:region:account-id:accesspoint/resource

    ARNs for objects accessed through an access point use the following format:
    arn:aws:s3:region:account-id:accesspoint/access-point-name/object/resource

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/access-points-naming.html

    The following table is a partial list of Amazon S3 operations and if they are compatible with access points.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/access-points-service-api-support.html

    The aws:ResourceTag condition key can only be used for S3 actions performed via an access point ARN for general
    purpose buckets and covers the underlying access point tags only.

    To allow tagging during the CreateAccessPoint API operation, you must create a policy that includes both the
    s3:TagResource and s3:CreateAccessPoint actions.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/access-points-tagging.html

This script copies, as they stand: each sentence saying what must permit a request through an access point (`permit`),
with what it is made through and each thing that may underlie one; each ARN format the naming page gives, with the
sentence introducing it, its placeholders as `{placeholder}` (`formats`); each sentence saying what an access point ARN
encodes (`encodes`); each condition key the policies page defines, with the sentence saying what it matches on (`keys`);
each example policy of the policies page, with its title (`examples`); and each cell of the compatibility table, with
its row's operation and its column, an access point attached to an S3 bucket, to an FSx volume or to an S3 recovery
point in AWS Backup (`operations`); each sentence of the tagging page saying whose tags a condition key covers on a
request made via an access point ARN (`resourceTags`); and each saying which actions a policy must include to allow
tagging during an operation (`tagOnCreate`). regen_iam_request_resources.py and regen_iam_tag_on_create.py read it.
Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_s3_access_points.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_s3_access_points.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import argparse
import html
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import fetch_url, text

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/s3-access-points.json"
GUIDE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/"
POLICIES = GUIDE + "access-points-policies.html"
NAMING = GUIDE + "access-points-naming.html"
COMPATIBILITY = GUIDE + "access-points-service-api-support.html"
TAGGING = GUIDE + "access-points-tagging.html"
# The pages, in the order `stale` takes them.
PAGES = (POLICIES, NAMING, COMPATIBILITY, TAGGING)

# "both the access point and the underlying bucket or Amazon FSx file system must permit the request", each thing that
# may underlie one parted by "or".
PERMIT_RE = re.compile(r"\bboth the (?P<through>[a-z ]+?) and the underlying (?P<underlying>[A-Za-z ]+?) must "
                       r"permit the request\b", re.IGNORECASE)
# "<Things> use the following format:" before a format.
FORMAT_RE = re.compile(r"^(?P<things>.+?) use the following format:$")
# "encode the <first> and the <second>".
ENCODES_RE = re.compile(r"\bencode (?P<first>the [^.]+?) and (?P<second>the [^.]+?)\.$")
# "you can use to match on <what>."
MATCHES_RE = re.compile(r"\bthat you can use to match on (?P<matches>[^.]+?)\.(?: |$)")
KEY_RE = re.compile(r"^[a-z0-9-]+:[A-Za-z]+$")
# "Example <n> – <title>"
EXAMPLE_RE = re.compile(r"^Example \d+ . (?P<title>.+)$")
# "The <key> condition key can only be used for S3 actions performed via an <via> for general purpose buckets and covers
# the underlying <covers> tags only."
RESOURCE_TAGS_RE = re.compile(r"^The (?P<key>[a-z0-9-]+:[A-Za-z]+) condition key can only be used for [^.]*? performed "
                              r"via an? (?P<via>[A-Za-z ]+?) for [^.]*? and covers the underlying (?P<covers>[a-z ]+?) "
                              r"tags only\.$")
# "To allow tagging during the <Operation> API operation, you must create a policy that includes both the <action> and
# <action> actions."
TAG_ON_CREATE_RE = re.compile(r"^To allow tagging during the (?P<operation>[A-Za-z]+) API operation, you must create a "
                              r"policy that includes both the (?P<first>[a-z0-9-]+:[A-Za-z]+) and "
                              r"(?P<second>[a-z0-9-]+:[A-Za-z]+) actions\.$")


def sentences(fragment: str) -> list[str]:
    """Each sentence of a paragraph, as text."""
    return re.split(r"(?<=\.)\s+(?=[A-Z])", text(fragment))


def paragraphs(page: str) -> list[str]:
    return re.findall(r"<p>(.*?)</p>", page, re.S)


def code_text(fragment: str) -> str:
    """A code block as text, each replaceable part as `{part}`, its spacing kept."""
    marked = re.sub(r'<code class="replaceable">(.*?)</code>', lambda found: "{" + text(found.group(1)) + "}",
                    fragment, flags=re.S)
    return html.unescape(re.sub(r"<[^>]+>", "", marked))


def permit(page: str) -> list[dict]:
    found = []
    for paragraph in paragraphs(page):
        for sentence in sentences(paragraph):
            said = PERMIT_RE.search(sentence)
            if said is not None:
                found.append({"page": POLICIES, "sentence": sentence, "through": said.group("through"),
                              "underlying": said.group("underlying").split(" or ")})
    if not found:
        raise ValueError(f"{POLICIES} says nothing must permit a request through an access point: its layout changed")
    return found


def formats(page: str) -> list[dict]:
    found = []
    for intro, block in re.findall(r"<p>([^<]*?use the following format:)</p>\s*<pre[^>]*>(.*?)</pre>", page, re.S):
        sentence = text(intro)
        said = FORMAT_RE.match(sentence)
        format_ = code_text(block).strip()
        if said is not None and format_.startswith("arn:"):
            found.append({"page": NAMING, "sentence": sentence, "things": said.group("things"), "format": format_})
    if len(found) < 2:
        raise ValueError(f"{NAMING} gives {len(found)} ARN formats where the access point's and its objects' were "
                         f"read: its layout changed")
    return found


def encodes(page: str) -> list[dict]:
    found = []
    for paragraph in paragraphs(page):
        for sentence in sentences(paragraph):
            said = ENCODES_RE.search(sentence)
            if said is not None and "ARN" in sentence:
                found.append({"page": NAMING, "sentence": sentence,
                              "encoded": [said.group("first"), said.group("second")]})
    if not found:
        raise ValueError(f"{NAMING} says nothing an access point ARN encodes: its layout changed")
    return found


def keys(page: str) -> list[dict]:
    found = []
    for term, definition in re.findall(r"<dt>(.*?)</dt>\s*<dd>(.*?)</dd>", page, re.S):
        key = text(term)
        if not KEY_RE.match(key):
            continue
        first = paragraphs(definition)
        sentence = sentences(first[0])[0] if first else ""
        said = MATCHES_RE.search(sentence + " ")
        if said is None:
            raise ValueError(f"{POLICIES} defines {key} without saying what it matches on: its layout changed")
        found.append({"page": POLICIES, "key": key, "sentence": sentence, "matches": said.group("matches").strip()})
    if not found:
        raise ValueError(f"{POLICIES} defines no condition key: its layout changed")
    return found


def examples(page: str) -> list[dict]:
    """Each example of the policies page, with every policy its blocks give, in order."""
    found = []
    titled = r'<h6 class="awsdocs-block-title">(Example \d+[^<]*)</h6>'
    after = r'(?=<h6 class="awsdocs-block-title">Example \d+|<h2|$)'
    for title, body in re.findall(titled + r"(.*?)" + after, page, re.S):
        named = EXAMPLE_RE.match(text(title))
        if named is None:
            continue
        policies = []
        for block in re.findall(r"<pre[^>]*>(.*?)</pre>", body, re.S):
            written = code_text(block).strip()
            if not written.startswith("{"):
                continue
            try:
                policies.append(json.loads(written))
            except json.JSONDecodeError as e:
                raise ValueError(f"{POLICIES} gives Example {named.group('title')!r} a policy that is not JSON "
                                 f"({e}): its layout changed") from e
        if policies:
            found.append({"page": POLICIES, "title": named.group("title"), "policies": policies})
    if not found:
        raise ValueError(f"{POLICIES} gives no example policy: its layout changed")
    return found


def operations(page: str) -> list[dict]:
    tables = re.findall(r"<table[^>]*>(.*?)</table>", page, re.S)
    for table in tables:
        heads = [text(head) for head in re.findall(r"<th[^>]*>(.*?)</th>", table, re.S)]
        if len(heads) < 2 or heads[0] != "S3 operation":
            continue
        rows = []
        for row in re.findall(r"<tr>(.*?)</tr>", table, re.S):
            cells = re.findall(r"<td[^>]*>(.*?)</td>", row, re.S)
            if len(cells) < 2:
                continue
            name = re.search(r"<code[^>]*>(?:<a[^>]*>)?([A-Za-z][A-Za-z0-9]*)", cells[0])
            if name is None:
                raise ValueError(f"{COMPATIBILITY} has a row naming no operation: its layout changed")
            if len(cells) != len(heads):
                raise ValueError(f"{COMPATIBILITY} has a row of {len(cells)} cells under {len(heads)} headings: "
                                 f"its layout changed")
            rows += [{"page": COMPATIBILITY, "operation": name.group(1), "row": text(cells[0]), "column": head,
                      "said": text(cell)} for head, cell in zip(heads[1:], cells[1:])]
        if rows:
            return rows
    raise ValueError(f"{COMPATIBILITY} has no table of S3 operations: its layout changed")


def tagging_sentences(page: str, pattern: re.Pattern, what: str) -> list[re.Match]:
    """The sentences of the tagging page `pattern` reads, as matched; refused when there is none."""
    found = [(sentence, said) for paragraph in paragraphs(page) for sentence in sentences(paragraph)
             if (said := pattern.match(sentence)) is not None]
    if not found:
        raise ValueError(f"{TAGGING} says nothing of {what}: its layout changed")
    return found


def resource_tags(page: str) -> list[dict]:
    return [{"page": TAGGING, "sentence": sentence, "key": said.group("key"), "via": said.group("via"),
             "covers": said.group("covers")}
            for sentence, said in tagging_sentences(page, RESOURCE_TAGS_RE, "whose tags a key covers")]


def tag_on_create(page: str) -> list[dict]:
    return [{"page": TAGGING, "sentence": sentence, "operation": said.group("operation"),
             "actions": [said.group("first"), said.group("second")]}
            for sentence, said in tagging_sentences(page, TAG_ON_CREATE_RE, "tagging during an operation")]


def build(fetch) -> dict:
    policies, naming, compatibility, tagging = (fetch(url) for url in PAGES)
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": f"tools/aws/{Path(__file__).name}",
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What the S3 user guide's pages on access points say a request made through one is checked on: "
                    "what must permit it, the ARN formats and what they encode, the condition keys and what each "
                    "matches on, the example policies, the operations compatible with access points, whose tags a key "
                    "covers and what tagging during an operation needs, copied as they stand.",
        },
        **content(policies, naming, compatibility, tagging),
    }


def content(policies: str, naming: str, compatibility: str, tagging: str) -> dict:
    return {"permit": permit(policies), "formats": formats(naming), "encodes": encodes(naming),
            "keys": keys(policies), "examples": examples(policies), "operations": operations(compatibility),
            "resourceTags": resource_tags(tagging), "tagOnCreate": tag_on_create(tagging)}


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    built = content(*pages)
    return {name: vendored.get(name) for name in built} != built


def problems(pages: list[str]) -> list[str]:
    """Where the vendored file no longer says what the pages, as read, do."""
    if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), *pages):
        return [f"{OUTPUT.relative_to(REPO_ROOT)} no longer says what the S3 user guide does: run "
                f"tools/aws/fetch_s3_access_points.py and then make iam-request-resources-sync"]
    return []


def read_pages(fetch=fetch_url) -> list[str]:
    """The pages as they stand, in `PAGES`' order; OSError where one cannot be read."""
    return [fetch(url) for url in PAGES]


def fetch_all() -> list[str]:
    """The pages as they stand, for a generator verifying the vendored file (`stale`)."""
    return read_pages()


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        pages = read_pages(fetch)
    except OSError as e:
        print(f"error: could not read the S3 user guide ({e})", file=sys.stderr)
        return 2
    if args.verify:
        found = problems(pages)
        for problem in found:
            print(f"error: {problem}", file=sys.stderr)
        if not found:
            print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the S3 user guide")
        return 1 if found else 0
    built = build(lambda url: pages[PAGES.index(url)])
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['keys'])} keys, {len(built['operations'])} operations)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
