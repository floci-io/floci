#!/usr/bin/env python3
"""Vendor what the S3 user guide says a request made through an access point for directory buckets is checked on into
tools/aws/sources/s3express-access-points.json, a source of the request resource table.

AWS's Service Reference gives S3 Express One Zone an `accesspoint` type beside `bucket`, CreateSession acting on both,
and lists `s3express:DataAccessPointArn`, `s3express:DataAccessPointAccount` and `s3express:AccessPointNetworkOrigin`
on the access point operations, without saying when a request is checked on an access point or what the keys hold.
The user guide's pages on access points for directory buckets say it in words:

    For an application or user to access objects through an access point, both the access point and the underlying
    bucket policy must permit the request.

    Following is an example of an access point ARN:
    arn:aws:s3express:region:account-id:accesspoint/myaccesspoint--zoneID--xa-s3

    This example shows how to filter access by the Amazon resource name (ARN) of an access point and matches all
    access points for AWS account 111122223333 in Region region:

    This example shows a string operator that you can use to match on the account ID of the owner of an access point.

    This example shows a string operator that you can use to match on the network origin, either Internet or VPC.

    You can use s3express:Permissions to restrict access to specific API operations in access point scope.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/access-points-directory-buckets-policies.html

    You can use access points to access an object using the following S3 data operations.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/access-points-directory-buckets-service-api-support.html

and the IAM user guide's page on ARNs says what each part of an ARN holds:

    account-id: The ID of the AWS account that owns the resource, without the hyphens.

    https://docs.aws.amazon.com/IAM/latest/UserGuide/reference-arns.html

This script copies, as they stand: each sentence saying what must permit a request through an access point (`permit`),
with what it is made through and each thing that may underlie one; each example ARN the policies page gives, with the
sentence introducing it and the thing it is an ARN of, its placeholders as `{placeholder}` (`formats`); each part of an
ARN the IAM page defines, with the first sentence of its definition (`defined`); each condition key the policies page
defines with the sentence saying what it matches on (`keys`), and each it says restricts access in an access point's
scope, with the scope permissions it lists (`scoped`); and each operation the page of operations an access point takes
lists, with the sentence introducing the list (`operations`). A key the policies page defines in another wording, or
a page saying none of these, fails the run. regen_iam_request_resources.py reads it. Nothing in the output is written
by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_s3express_access_points.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_s3express_access_points.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import fetch_url, text
from fetch_s3_access_points import KEY_RE, MATCHES_RE, code_text, paragraphs, sentences

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/s3express-access-points.json"
GUIDE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/"
POLICIES = GUIDE + "access-points-directory-buckets-policies.html"
OPERATIONS = GUIDE + "access-points-directory-buckets-service-api-support.html"
ARNS = "https://docs.aws.amazon.com/IAM/latest/UserGuide/reference-arns.html"
# The pages, in the order `stale` takes them.
PAGES = (POLICIES, OPERATIONS, ARNS)

# "both the access point and the underlying bucket policy must permit the request": the underlying thing is the one
# whose policy must permit it.
PERMIT_RE = re.compile(r"\bboth the (?P<through>[a-z ]+?) and the underlying (?P<underlying>[a-z ]+?) policy must "
                       r"permit the request\b")
# "Following is an example of an access point ARN:" before an ARN.
EXAMPLE_ARN_RE = re.compile(r"\bFollowing is an example of an? (?P<thing>[a-z ]+?) ARN:$")
# "This example shows how to filter access by <what> and matches ..."
FILTER_RE = re.compile(r"\bhow to filter access by (?P<matches>[^.:]+?) and matches\b")
# "You can use <key> to restrict access to specific API operations in access point scope."
SCOPED_RE = re.compile(r"^You can use (?P<key>[a-z0-9-]+:[A-Za-z]+) to restrict access to specific API operations in "
                       r"access point scope\.$")
# "You can use access points to access an object using the following S3 data operations."
LISTED_RE = re.compile(r"^You can use access points to access an object using the following S3 data operations\.$")
# An operation's name, as a list item gives it.
OPERATION_RE = re.compile(r"^[A-Z][A-Za-z0-9]+$")


def permit(page: str) -> list[dict]:
    found = []
    for paragraph in paragraphs(page):
        for sentence in sentences(paragraph):
            said = PERMIT_RE.search(sentence)
            if said is not None:
                found.append({"page": POLICIES, "sentence": sentence, "through": said.group("through"),
                              "underlying": [said.group("underlying")]})
    if not found:
        raise ValueError(f"{POLICIES} says nothing must permit a request through an access point: its layout changed")
    return found


def formats(page: str) -> list[dict]:
    found = []
    for intro, block in re.findall(r"<p>((?:(?!</p>).)*?ARN:)</p>\s*<pre[^>]*>(.*?)</pre>", page, re.S):
        sentence = sentences(intro)[-1]
        said = EXAMPLE_ARN_RE.search(sentence)
        format_ = code_text(block).strip()
        if said is not None and format_.startswith("arn:"):
            found.append({"page": POLICIES, "sentence": sentence, "thing": said.group("thing"), "format": format_})
    if not found:
        raise ValueError(f"{POLICIES} gives no example access point ARN: its layout changed")
    return found


def defined(page: str) -> list[dict]:
    """Each part of an ARN the IAM page's ARN format section defines, with the first sentence of its definition."""
    section = page[page.find(">ARN format<"):]
    found = []
    for term, definition in re.findall(r"<dt>\s*<span class=\"term\">\s*<code class=\"replaceable\">([a-z-]+)</code>"
                                       r"\s*</span>\s*</dt>\s*<dd>(.*?)</dd>", section, re.S):
        first = paragraphs(definition)
        if first:
            found.append({"page": ARNS, "placeholder": term, "sentence": sentences(first[0])[0]})
    if not any(row["placeholder"] == "account-id" for row in found):
        raise ValueError(f"{ARNS} defines no account-id part of an ARN: its layout changed")
    return found


def keys(page: str) -> tuple[list[dict], list[dict]]:
    """The condition keys the policies page defines, each with what it matches on, and those it says restrict access in
    an access point's scope, each with the scope permissions it lists."""
    matched, scoped = [], []
    for term, definition in re.findall(r"<dt>(.*?)</dt>\s*<dd>(.*?)</dd>", page, re.S):
        key = text(term)
        if not KEY_RE.match(key):
            continue
        first = paragraphs(definition)
        sentence = sentences(first[0])[0] if first else ""
        restricts = SCOPED_RE.match(sentence)
        said = MATCHES_RE.search(sentence + " ") or FILTER_RE.search(sentence)
        if restricts is not None and restricts.group("key") == key:
            listed = [text(item) for item in re.findall(r"<li[^>]*>(.*?)</li>", definition, re.S)]
            if not listed:
                raise ValueError(f"{POLICIES} says {key} restricts access in an access point's scope without listing "
                                 f"what it may hold: its layout changed")
            scoped.append({"page": POLICIES, "key": key, "sentence": sentence, "permissions": listed})
        elif said is not None:
            matched.append({"page": POLICIES, "key": key, "sentence": sentence,
                            "matches": said.group("matches").strip()})
        else:
            raise ValueError(f"{POLICIES} defines {key} in words this script does not read ({sentence!r}): its layout "
                             f"changed")
    if not matched:
        raise ValueError(f"{POLICIES} defines no condition key: its layout changed")
    return matched, scoped


def operations(page: str) -> list[dict]:
    """Each operation the page lists after the sentence introducing the operations an access point takes."""
    found = []
    for intro, items in re.findall(r"<p>((?:(?!</p>).)*?)</p>\s*<div class=\"itemizedlist\">\s*<ul[^>]*>(.*?)</ul>",
                                   page, re.S):
        sentence = text(intro)
        if not LISTED_RE.match(sentence):
            continue
        for item in re.findall(r"<li[^>]*>(.*?)</li>", items, re.S):
            name = text(item)
            if not OPERATION_RE.match(name):
                raise ValueError(f"{OPERATIONS} lists {name!r}, no operation's name: its layout changed")
            found.append({"page": OPERATIONS, "sentence": sentence, "operation": name})
    if not found:
        raise ValueError(f"{OPERATIONS} lists no operation an access point takes: its layout changed")
    return found


def build(fetch) -> dict:
    policies, listing, arns = (fetch(url) for url in PAGES)
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": f"tools/aws/{Path(__file__).name}",
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "What the S3 user guide's pages on access points for directory buckets say a request made through "
                    "one is checked on: what must permit it, the example access point ARN, the condition keys and "
                    "what each matches on, the key restricting access in an access point's scope, and the operations "
                    "an access point takes; and what the IAM user guide says each part of an ARN holds, copied as "
                    "they stand.",
        },
        **content(policies, listing, arns),
    }


def content(policies: str, listing: str, arns: str) -> dict:
    matched, scoped = keys(policies)
    return {"permit": permit(policies), "formats": formats(policies), "defined": defined(arns), "keys": matched,
            "scoped": scoped, "operations": operations(listing)}


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    built = content(*pages)
    return {name: vendored.get(name) for name in built} != built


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
        if args.verify:
            if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), *read_pages(fetch)):
                print(f"{OUTPUT.relative_to(REPO_ROOT)} no longer says what the S3 and IAM user guides do: run "
                      f"tools/aws/fetch_s3express_access_points.py and then make iam-request-resources-sync",
                      file=sys.stderr)
                return 1
            print(f"{OUTPUT.relative_to(REPO_ROOT)} matches the S3 and IAM user guides")
            return 0
        written = build(fetch)
    except (OSError, ValueError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 2
    OUTPUT.write_text(json.dumps(written, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(written['keys'])} keys, {len(written['operations'])} "
          f"operations)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
