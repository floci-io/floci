#!/usr/bin/env python3
"""Vendor what the S3 user guide says a request made through a Multi-Region Access Point is checked on into
tools/aws/sources/s3-multi-region-access-points.json, a source of the request resource table.

AWS's Service Reference gives S3 a `multiregionaccesspoint` type, `arn:${Partition}:s3::${Account}:accesspoint/
${AccessPointAlias}`, which only the Multi-Region Access Point control actions act on, and its data actions act on
`accesspoint` and `accesspointobject`, whose formats an ARN with no Region fills. botocore documents no member of an S3
operation as taking a Multi-Region Access Point, and names one only in CopyObject's documentation, in the copy note
below. The user guide's pages on them say the rest in words:

    For a cross-account request to succeed, the following policies must permit the operation:

    For same account requests, only the underlying IAM policy, which grants the appropriate access, is required.

    Amazon S3 evaluates only the bucket policy of the bucket that the Multi-Region Access Point routes the request to.

    For any request that is made through a Multi-Region Access Point, Amazon S3 evaluates the Block Public Access
    settings for:

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/MultiRegionAccessPointPermissions.html

    Multi-Region Access Point ARNs use the following format:

    ARNs for objects that are accessed through a Multi-Region Access Point use the following format:

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/MultiRegionAccessPointRequests.html

    The following S3 operations can accept Multi-Region Access Point ARNs:

    Multi-Region Access Points supports copy operations using Multi-Region Access Points only as a destination when
    using the Multi-Region Access Point ARN.

    You can use the following Amazon S3 control plane operations to create and manage your Multi-Region Access Points:

    In addition, you must grant the s3:ListAllMyBuckets permission to the user, role, or other AWS Identity and Access
    Management (IAM) entity that makes a request to manage a Multi-Region Access Point.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/MrapOperations.html

This script copies, as they stand: the sentence saying which policies must permit a cross-account request, with each
policy it lists (`permit`); the sentence saying which one a same-account request needs (`sameAccount`); the sentence
saying whose bucket policy is evaluated (`routed`); the sentence introducing the Block Public Access settings evaluated,
with each it lists (`blockPublicAccess`); each ARN format the requests page gives, with the sentence introducing it, its
placeholders as `{placeholder}` (`formats`); each condition key an example policy of the permissions and operations
pages compares, with its operator and value, the example's placeholders as `{placeholder}` (`conditions`); each data
plane operation listed as accepting a Multi-Region Access Point ARN (`operations`) and the note on copies (`copy`); each
control plane operation listed (`control`); and each sentence saying what a request managing one needs granted
(`needs`). regen_iam_request_resources.py reads it. Nothing in the output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_s3_multi_region_access_points.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_s3_multi_region_access_points.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url, text
from fetch_s3_access_points import FORMAT_RE, KEY_RE, code_text, sentences

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/s3-multi-region-access-points.json"
GUIDE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/"
PERMISSIONS = GUIDE + "MultiRegionAccessPointPermissions.html"
REQUESTS = GUIDE + "MultiRegionAccessPointRequests.html"
OPERATIONS = GUIDE + "MrapOperations.html"
# The pages, in the order `stale` takes them.
PAGES = (PERMISSIONS, REQUESTS, OPERATIONS)
FIELDS = ("permit", "sameAccount", "routed", "blockPublicAccess", "formats", "conditions", "operations", "copy",
          "control", "needs")

# "For a cross-account request to succeed, the following policies must permit the operation:" before a list.
PERMIT_RE = re.compile(r"\bthe following policies must permit the operation:$")
# "For same account requests, only the underlying IAM policy, which grants the appropriate access, is required."
SAME_ACCOUNT_RE = re.compile(r"^For same account requests, only the underlying (?P<policy>[A-Za-z ]+?) policy, which "
                             r"grants the appropriate access, is required\.$")
# "Amazon S3 evaluates only the bucket policy of the bucket that the Multi-Region Access Point routes the request to."
ROUTED_RE = re.compile(r"^Amazon S3 evaluates only the (?P<policy>[a-z ]+?) policy of the (?P<thing>[a-z ]+?) that the "
                       r"(?P<through>[A-Za-z -]+?) routes the request to\.$")
# "For any request that is made through a Multi-Region Access Point, Amazon S3 evaluates the Block Public Access
# settings for:" before a list.
BLOCK_PUBLIC_ACCESS_RE = re.compile(r"\bAmazon S3 evaluates the Block Public Access settings for:$")
# "The following S3 operations can accept Multi-Region Access Point ARNs:" before a list.
ACCEPTED_RE = re.compile(r"\bThe following S3 operations can accept (?P<thing>[A-Za-z -]+?) ARNs:$")
# "Multi-Region Access Points supports copy operations using Multi-Region Access Points only as a destination when
# using the Multi-Region Access Point ARN."
COPY_RE = re.compile(r"^(?P<things>[A-Za-z0-9 -]+?) supports? (?P<claim>copy operations using [A-Za-z -]+? only as a "
                     r"destination\b[^.]*\.)$")
# "You can use the following Amazon S3 control plane operations to create and manage your Multi-Region Access Points:"
# before a list.
CONTROL_RE = re.compile(r"^You can use the following Amazon S3 control plane operations to create and manage your "
                        r"(?P<things>[A-Za-z -]+?):$")
# "you must grant the s3:ListAllMyBuckets permission to the user, role, or other [...] entity that makes a request to
# manage a Multi-Region Access Point."
NEEDS_RE = re.compile(r"\byou must grant the (?P<action>[a-z0-9-]+:[A-Za-z]+) permission to the user, role, or other "
                      r"[^.]+? that makes a request to (?P<what>[^.]+?)\.$")
# An operation's name, as a list item gives it.
OPERATION_RE = re.compile(r"^[A-Z][A-Za-z0-9]+$")
# A paragraph and the list right after it.
LISTED_RE = re.compile(r"<p>((?:(?!</p>).)*?)</p>\s*<div class=\"itemizedlist\">\s*<ul[^>]*>(.*?)</ul>", re.S)


def page_sentences(page: str) -> list[str]:
    """Each sentence of each paragraph of the page, in order."""
    return [sentence for paragraph in re.findall(r"<p>(.*?)</p>", page, re.S) for sentence in sentences(paragraph)]


def listed(page: str, url: str, pattern: re.Pattern, what: str) -> list[tuple[str, list[str]]]:
    """Each list the page gives after a paragraph whose last sentence `pattern` finds, with that sentence and the text
    of each item; refused where there is none."""
    found = []
    for intro, items in LISTED_RE.findall(page):
        sentence = sentences(intro)[-1]
        if pattern.search(sentence):
            found.append((sentence, [text(item) for item in re.findall(r"<li[^>]*>(.*?)</li>", items, re.S)]))
    if not found:
        raise ValueError(f"{url} lists no {what}: its layout changed")
    return found


def said(page: str, url: str, pattern: re.Pattern, what: str) -> list[dict]:
    """Each sentence of the page `pattern` matches whole; refused where there is none."""
    found = [{"page": url, "sentence": sentence} for sentence in page_sentences(page) if pattern.match(sentence)]
    if not found:
        raise ValueError(f"{url} no longer says {what}: its layout changed")
    return found


def permit(page: str) -> list[dict]:
    return [{"page": PERMISSIONS, "sentence": sentence, "policies": items}
            for sentence, items in listed(page, PERMISSIONS, PERMIT_RE, "policies that must permit a request")]


def block_public_access(page: str) -> list[dict]:
    return [{"page": PERMISSIONS, "sentence": sentence, "settings": items}
            for sentence, items in listed(page, PERMISSIONS, BLOCK_PUBLIC_ACCESS_RE, "Block Public Access settings")]


def formats(page: str) -> list[dict]:
    found = []
    for intro, block in re.findall(r"<p>((?:(?!</p>).)*?use the following format:)</p>\s*<p>\s*<code class=\"code\">"
                                   r"(.*?)</code></p>", page, re.S):
        sentence = sentences(intro)[-1]
        named = FORMAT_RE.match(sentence)
        format_ = code_text(block).strip()
        if named is not None and format_.startswith("arn:"):
            found.append({"page": REQUESTS, "sentence": sentence, "things": named.group("things"), "format": format_})
    if len(found) < 2:
        raise ValueError(f"{REQUESTS} gives {len(found)} ARN formats where a Multi-Region Access Point's and its "
                         f"objects' were read: its layout changed")
    return found


def conditions(page: str, url: str) -> list[dict]:
    """Each condition key an example policy of the page compares, with its operator and each value, in order."""
    found = []
    for block in re.findall(r"<pre[^>]*>(.*?)</pre>", page, re.S):
        written = code_text(block).strip()
        if not written.startswith("{"):
            continue
        try:
            policy = json.loads(written)
        except json.JSONDecodeError as e:
            raise ValueError(f"{url} gives an example policy that is not JSON ({e}): its layout changed") from e
        statements = policy.get("Statement", [])
        for statement in statements if isinstance(statements, list) else [statements]:
            for operator, compared in (statement.get("Condition") or {}).items():
                for key, values in compared.items():
                    if KEY_RE.match(key):
                        for value in values if isinstance(values, list) else [values]:
                            found.append({"page": url, "operator": operator, "key": key, "value": value})
    return found


def operations(page: str, pattern: re.Pattern, what: str) -> list[dict]:
    found = []
    for sentence, items in listed(page, OPERATIONS, pattern, what):
        for name in items:
            if not OPERATION_RE.match(name):
                raise ValueError(f"{OPERATIONS} lists {name!r} among the {what}, no operation's name: its layout "
                                 f"changed")
            found.append({"page": OPERATIONS, "sentence": sentence, "operation": name})
    return found


def needs(page: str) -> list[dict]:
    found = []
    for sentence in page_sentences(page):
        named = NEEDS_RE.search(sentence)
        if named is not None:
            found.append({"page": OPERATIONS, "sentence": sentence, "action": named.group("action"),
                          "what": named.group("what")})
    if not found:
        raise ValueError(f"{OPERATIONS} no longer says what a request managing a Multi-Region Access Point needs "
                         f"granted: its layout changed")
    return found


def content(permissions: str, requests: str, listing: str) -> dict:
    conditions_ = []
    for page, url in ((permissions, PERMISSIONS), (listing, OPERATIONS)):
        compared = conditions(page, url)
        if not compared:
            raise ValueError(f"{url} gives no example policy comparing a condition key: its layout changed")
        conditions_ += compared
    return {
        "permit": permit(permissions),
        "sameAccount": said(permissions, PERMISSIONS, SAME_ACCOUNT_RE, "what a same-account request needs"),
        "routed": said(permissions, PERMISSIONS, ROUTED_RE, "whose bucket policy is evaluated"),
        "blockPublicAccess": block_public_access(permissions),
        "formats": formats(requests),
        "conditions": conditions_,
        "operations": operations(listing, ACCEPTED_RE, "operations accepting a Multi-Region Access Point ARN"),
        "copy": said(listing, OPERATIONS, COPY_RE, "how copies use a Multi-Region Access Point"),
        "control": operations(listing, CONTROL_RE, "control plane operations"),
        "needs": needs(listing),
    }


def build(fetch) -> dict:
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": f"tools/aws/{Path(__file__).name}",
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What the S3 user guide's pages on Multi-Region Access Points say a request made through one is "
                    "checked on: the policies that must permit it, cross-account and in the same account, whose bucket "
                    "policy is evaluated, the Block Public Access settings evaluated, the ARN formats, the condition "
                    "keys their example policies compare, the operations accepting a Multi-Region Access Point ARN, "
                    "the control plane operations and what a request managing one needs granted, copied as they "
                    "stand.",
        },
        **content(*(fetch(url) for url in PAGES)),
    }


def fetch_all(fetch=fetch_url) -> dict[str, str]:
    """The pages as they stand, by URL, for a generator verifying the vendored file (`stale`)."""
    return {url: fetch(url) for url in PAGES}


def stale(vendored: dict, pages: dict[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return vendored_sources.stale(vendored, build(pages.__getitem__), FIELDS)


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build, "the S3 user guide",
                                "iam-request-resources-sync",
                                lambda built: f"{len(built['operations'])} operations, {len(built['control'])} control "
                                              f"plane operations, {len(built['conditions'])} compared keys")


if __name__ == "__main__":
    sys.exit(main())
