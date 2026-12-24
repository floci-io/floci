#!/usr/bin/env python3
"""Vendor what AWS says the Systems Manager condition keys of a document and of a session hold into
tools/aws/sources/ssm-condition-keys.json, a source of the request resource table and of Systems Manager's shapes.

AWS's Service Reference lists `ssm:DocumentType` and `ssm:DocumentCategories` on a document, and
`ssm:resourceTag/aws:ssmmessages:session-id` and `ssm:resourceTag/aws:ssmmessages:target-id` on a session, without
saying what of either each holds. Two pages do:

    ssm:DocumentCategories  Filters access by verifying that a user has permission to access a document belonging to a
                            specific category enum
    ssm:DocumentType        ... a document belonging to a specific document type. Only available in "aws", "aws-cn",
                            and "aws-us-gov" partitions

    https://docs.aws.amazon.com/service-authorization/latest/reference/list_awssystemsmanager.html

    "Session Manager applies two resource tags to the session. The first resource tag is aws:ssmmessages:target-id,
    with which you specify the ID of the managed node ... The other resource tag is aws:ssmmessages:session-id, whose
    value is the user ID of the caller that started the session. This value matches the aws:userid policy variable."

    https://docs.aws.amazon.com/systems-manager/latest/userguide/getting-started-restrict-access-examples.html

This script copies the row of each document key with the property it names, in the words of the row run together
(`CategoryEnum`), and the partitions it is limited to, and each tag with the sentence giving its value, what that
sentence says the value is, and the characters the user guide says an ID can hold "for the system tags to be applied".
Nothing in the output is written by hand; regen_iam_request_resources.py and regen_ssm_shapes.py read it, each finding
the property in botocore's model.

Run from anywhere in the repo:
    python3 tools/aws/fetch_ssm_conditions.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_ssm_conditions.py --verify  # online: the file still says what the pages do
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from collections.abc import Callable, Mapping
from datetime import datetime, timezone
from pathlib import Path

from fetch_eks_conditions import fetch_url, key_rows, text

KEYS_PAGE = "https://docs.aws.amazon.com/service-authorization/latest/reference/list_awssystemsmanager.html"
SESSIONS_PAGE = ("https://docs.aws.amazon.com/systems-manager/latest/userguide/"
                 "getting-started-restrict-access-examples.html")
PAGES = (KEYS_PAGE, SESSIONS_PAGE)
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/ssm-condition-keys.json"

KEY_RE = re.compile(r"^ssm:\S+$")
# A row naming the property of a document it filters on, in words, and the partitions the key is limited to.
DOCUMENT_ROW_RE = re.compile(r"^Filters access by verifying that a user has permission to access a document belonging to "
                             r"a specific (?P<named>[a-z]+(?: [a-z]+)*)"
                             r"(?:\. Only available in (?P<partitions>.+) partitions)?\.?$")
PARTITION_RE = re.compile(r'"([a-z0-9-]+)"')
# A key on a tag that is no placeholder: the tag's own key.
TAG_KEY_RE = re.compile(r"^ssm:resourceTag/(?P<tag>aws:\S+)$")
APPLIED = "Session Manager applies two resource tags to the session."
CUSTOM_REFUSED = "Session Manager doesn't support custom tags for this IAM access control policy."
# The sentence giving a tag its value: the ID of a thing the session has, or the one a policy variable resolves to.
THING_RE = r"resource tag is {tag} ?, with which you specify the ID of the (?P<thing>[a-z ]+?) that [^.]+\."
VARIABLE_RE = (r"resource tag is {tag} ?, whose value is [^.]+\. This value matches the (?P<variable>aws:[A-Za-z]+) "
               r"policy variable\.")
CHARACTERS_RE = re.compile(r"For the system tags to be applied, the ID you supply can contain the following characters "
                           r"only: (?P<characters>.+? and \S+) \.")
LISTED_RE = re.compile(r" ?, (?:and )?")


def listed_document_keys(page: str) -> set[str]:
    """The service's own keys the page's table of resource types lists on a document, those on its tags aside."""
    for row in re.findall(r"<tr>(.*?)</tr>", page, re.S):
        cells = [text(cell) for cell in re.findall(r"<td[^>]*>(.*?)</td>", row, re.S)]
        if len(cells) == 3 and cells[0] == "document" and cells[1].startswith("arn:"):
            return {key for key in cells[2].split() if KEY_RE.match(key) and not key.startswith("ssm:resourceTag/")}
    raise ValueError(f"{KEYS_PAGE} lists no resource type document: its layout changed")


def document_keys(page: str) -> list[dict]:
    """Each key whose row filters on a property of a document, with the property and the partitions it is limited to.
    Refused where they are not the keys the page lists on a document, so a row reworded drops no key unseen."""
    keys = []
    for key, row in key_rows(page, KEY_RE, KEYS_PAGE):
        found = DOCUMENT_ROW_RE.match(row)
        if found is None:
            continue
        entry = {"key": key, "member": "".join(word.capitalize() for word in found.group("named").split())}
        if found.group("partitions") is not None:
            entry["partitions"] = PARTITION_RE.findall(found.group("partitions"))
            if not entry["partitions"]:
                raise ValueError(f"{KEYS_PAGE} limits {key} to partitions it does not quote: its layout changed")
        keys.append({**entry, "row": row})
    listed = listed_document_keys(page)
    if not keys or {entry["key"] for entry in keys} != listed:
        raise ValueError(f"{KEYS_PAGE} lists {sorted(listed)} on a document, and its rows name the property of "
                         f"{sorted(entry['key'] for entry in keys)}: its wording changed")
    return sorted(keys, key=lambda entry: entry["key"])


def session_tags(keys_page: str, sessions_page: str) -> dict:
    """The tags Session Manager applies to a session: each with its key, the sentence giving its value and the value,
    and the characters an ID can hold for them to be applied. Refused where the user guide gives a tag of the key table
    no value, or no longer says a session takes no tag but these."""
    words = text(sessions_page)
    for sentence in (APPLIED, CUSTOM_REFUSED):
        if sentence not in words:
            raise ValueError(f"{SESSIONS_PAGE} no longer says \"{sentence}\"")
    tags = []
    for key, _ in key_rows(keys_page, KEY_RE, KEYS_PAGE):
        named = TAG_KEY_RE.match(key)
        if named is None:
            continue
        tag = named.group("tag")
        thing = re.search(THING_RE.format(tag=re.escape(tag)), words)
        variable = re.search(VARIABLE_RE.format(tag=re.escape(tag)), words)
        if (thing is None) == (variable is None):
            raise ValueError(f"{SESSIONS_PAGE} gives the tag {tag} no one value: its wording changed")
        value = {"idOf": thing.group("thing")} if thing else {"policyVariable": variable.group("variable")}
        tags.append({"key": key, "tag": tag, **value, "sentence": (thing or variable).group(0)})
    if len(tags) != 2:
        raise ValueError(f"{KEYS_PAGE} lists {len(tags)} keys on a session's tags, where the user guide says two are "
                         f"applied")
    characters = CHARACTERS_RE.search(words)
    if characters is None:
        raise ValueError(f"{SESSIONS_PAGE} no longer gives the characters an ID can hold: its wording changed")
    return {"tags": sorted(tags, key=lambda entry: entry["tag"]),
            "characters": LISTED_RE.split(characters.group("characters"))}


def build(pages: Mapping[str, str]) -> dict:
    return {
        "_source": {
            "pages": list(PAGES),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each Systems Manager key whose row filters on a property of a document, with the property and the "
                    "partitions the row gives and the row as it stands, and each tag Session Manager applies to a "
                    "session, with the sentence giving its value.",
        },
        "documentKeys": document_keys(pages[KEYS_PAGE]),
        "sessionTags": session_tags(pages[KEYS_PAGE], pages[SESSIONS_PAGE]),
    }


def fetch_all(fetch: Callable[[str], str] = fetch_url) -> tuple[dict[str, str]]:
    return ({url: fetch(url) for url in PAGES},)


def stale(vendored: Mapping, pages: Mapping[str, str]) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return any(vendored.get(key) != value for key, value in build(pages).items() if key != "_source")


def main(argv: list[str] | None = None, fetch: Callable[[str], str] = fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        pages, = fetch_all(fetch)
    except OSError as e:
        print(f"error: could not read AWS's Systems Manager pages ({e})", file=sys.stderr)
        return 2
    if args.verify:
        if stale(json.loads(OUTPUT.read_text(encoding="utf-8")), pages):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what AWS's Systems Manager pages do: run "
                  f"tools/aws/fetch_ssm_conditions.py, then make iam-request-resources-sync and make aws-data-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches AWS's Systems Manager pages")
        return 0
    built = build(pages)
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['documentKeys'])} document keys, "
          f"{len(built['sessionTags']['tags'])} session tags)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
