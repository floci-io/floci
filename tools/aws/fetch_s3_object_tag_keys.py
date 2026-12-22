#!/usr/bin/env python3
"""Vendor what the S3 user guide says each object tag condition key holds into
tools/aws/sources/s3-object-tag-keys.json, a source of the S3 Control tag condition key table and of the tag-on-create
table.

AWS's Service Reference lists `s3:ExistingObjectTag/<key>`, `s3:RequestObjectTagKeys` and `s3:RequestObjectTag/<key>`
on S3's actions without saying where their values come from. The S3 user guide's page on tagging and access control
policies does, one bullet for each key:

    s3:ExistingObjectTag/<tag-key> - Use this condition key to verify that an existing object tag has the specific tag
    key and value.
    Note: When granting permissions for the PUT Object and DELETE Object operations, this condition key is not
    supported. That is, you cannot create a policy to grant or deny a user permissions to delete or overwrite an
    object based on its existing tags.
    s3:RequestObjectTagKeys - Use this condition key to restrict the tag keys that you want to allow on objects. This
    is useful when adding tags to objects using the PutObjectTagging and PutObject, and POST object requests.
    s3:RequestObjectTag/<tag-key> - Use this condition key to restrict the tag keys and values that you want to allow
    on objects. This is useful when adding tags to objects using the PutObjectTagging and PutObject, and POST Bucket
    requests.

    https://docs.aws.amazon.com/AmazonS3/latest/userguide/tagging-and-policies.html

This script copies each bullet's sentences, with what the key holds as the bullet says it (`existingTags`, the tags of
the existing object, a key for each; `requestTagKeys`, the keys of the tags a request adds; `requestTags`, those tags,
a key for each), the requests the bullet names, the operations its note says the key is not supported for with the
note's sentence saying no policy decides an object's deletion or overwrite by it, and the key as the Service
Authorization Reference's table of S3's keys spells it, its placeholder for the tag's key aside:

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazons3.html

A bullet missing, a key holding the same thing twice, or a key the reference's table does not give fails the run.
Nothing in the output is written by hand; regen_s3control_tag_condition_keys.py reads the existing-tag key and
regen_iam_tag_on_create.py the request-tag pair from it.

Run from anywhere in the repo:
    python3 tools/aws/fetch_s3_object_tag_keys.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_s3_object_tag_keys.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import json
import re
import sys
from datetime import datetime, timezone
from pathlib import Path

import vendored_sources
from fetch_eks_conditions import fetch_url, key_rows, text

REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/s3-object-tag-keys.json"
GUIDE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/tagging-and-policies.html"
REFERENCE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazons3.html"
# The pages, in the order `stale` takes them.
PAGES = (GUIDE, REFERENCE)
# What --verify compares, the file's date aside.
FIELDS = ("keys",)

KEY_RE = re.compile(r"^s3:[A-Za-z0-9/<>${}-]+$")
# A key the bullet names, its placeholder for a tag's key written `<tag-key>`.
GUIDE_KEY = r"s3:[A-Za-z]+(?:/ ?<tag-key>)?"
# The requests a bullet names: "the PutObjectTagging and PutObject, and POST object requests".
REQUESTS = r"(?P<requests>[A-Za-z ,]+?) requests"
# Each bullet, by what it says its key holds.
BULLETS = {
    "existingTags": re.compile(rf"(?P<key>{GUIDE_KEY}) [\u2013-] (?P<sentence>Use this condition key to verify that an "
                               rf"existing object tag has the specific tag key and value\.) Note "
                               rf"(?P<note>When granting permissions for the (?P<operations>[A-Za-z ]+?) operations, "
                               rf"this condition key is not supported\.) (?P<overwrite>That is, you cannot create a "
                               rf"policy to grant or deny a user permissions to delete or overwrite an object based on "
                               rf"its existing tags\.)"),
    "requestTagKeys": re.compile(rf"(?P<key>{GUIDE_KEY}) [\u2013-] (?P<sentence>Use this condition key to restrict "
                                 rf"the tag keys that you want to allow on objects\. This is useful when adding tags "
                                 rf"to objects using the {REQUESTS}\.)"),
    "requestTags": re.compile(rf"(?P<key>{GUIDE_KEY}) [\u2013-] (?P<sentence>Use this condition key to restrict the "
                              rf"tag keys and values that you want to allow on objects\. This is useful when adding "
                              rf"tags to objects using the {REQUESTS}\.)"),
}
# The words a bullet joins the requests or operations it names with.
JOINS_RE = re.compile(r",? and |, ")


def names(listed: str) -> list[str]:
    """The requests or operations `listed` names, as it names them: "PutObjectTagging and PutObject, and POST object"
    gives the three."""
    return [name for name in JOINS_RE.split(listed) if name]


def spelled(key: str, rows: dict[str, str]) -> str:
    """The key the reference's table gives for the guide's `key`: the same key, its placeholder for a tag's key written
    as the table writes it."""
    name, _, placeholder = key.replace(" ", "").partition("/")
    found = [row for row in rows if row.partition("/")[0] == name and bool(row.partition("/")[2]) == bool(placeholder)]
    if len(found) != 1:
        raise ValueError(f"{REFERENCE} gives {len(found)} keys for {GUIDE}'s {key}, not one: their layout changed")
    return found[0]


def build(fetch) -> dict:
    guide = text(fetch(GUIDE))
    rows = dict(key_rows(fetch(REFERENCE), KEY_RE, REFERENCE))
    keys = []
    for holds, pattern in BULLETS.items():
        found = list(pattern.finditer(guide))
        if len(found) != 1:
            raise ValueError(f"{GUIDE} has {len(found)} bullets saying a key holds {holds}, not one: its layout "
                             f"changed")
        bullet = found[0]
        entry = {"key": spelled(bullet.group("key"), rows), "holds": holds,
                 "guideKey": bullet.group("key").replace(" ", ""), "sentence": bullet.group("sentence")}
        if "requests" in pattern.groupindex:
            entry["requests"] = names(bullet.group("requests"))
        if "note" in pattern.groupindex:
            entry["notSupported"] = {"operations": names(bullet.group("operations")), "sentence": bullet.group("note"),
                                     "overwriteOrDeleteSentence": bullet.group("overwrite")}
        keys.append(entry)
    if len({entry["key"] for entry in keys}) != len(keys):
        raise ValueError(f"{GUIDE} says one key holds two things: its layout changed")
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each object tag condition key the S3 user guide's page on tagging and access control policies "
                    "gives a bullet, with what the bullet says it holds, its sentences and the requests or operations "
                    "it names, copied as they stand, and the key as the Service Authorization Reference's table of "
                    "S3's condition keys spells it.",
        },
        "keys": keys,
    }


def stale(vendored: dict, *pages: str) -> bool:
    """Whether the pages, given in the order of PAGES, now give something other than the vendored file, its date
    aside."""
    read = dict(zip(PAGES, pages))
    return vendored_sources.stale(vendored, build(read.__getitem__), FIELDS)


def problems(pages: list[str]) -> list[str]:
    """Where the vendored file no longer says what the pages, as read in the order of PAGES, do."""
    if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), *pages):
        return [f"{OUTPUT.relative_to(REPO_ROOT)} no longer says what the S3 user guide does: run "
                f"tools/aws/fetch_s3_object_tag_keys.py and then make s3control-tag-condition-keys-sync"]
    return []


def read_pages(fetch=fetch_url) -> list[str]:
    """The pages as they stand, in the order of PAGES; OSError where one cannot be read."""
    return [fetch(url) for url in PAGES]


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    return vendored_sources.run(argv, __doc__, __file__, OUTPUT, PAGES, FIELDS, fetch, build,
                                "the S3 user guide and the Service Authorization Reference",
                                "s3control-tag-condition-keys-sync", lambda built: f"{len(built['keys'])} keys")


if __name__ == "__main__":
    sys.exit(main())
