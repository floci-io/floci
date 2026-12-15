#!/usr/bin/env python3
"""Vendor the condition keys each service's block public access page trusts, with the data type AWS gives each key,
into tools/aws/sources/public-access-trusted-keys.json, the source of regen_public_access_trusted_keys.py.

A resource policy that allows everyone is public unless its condition pins the caller with a key the service trusts.
Botocore and the Service Reference say nothing of which keys those are; each service's guide lists them:

    To be considered non-public, a bucket policy must grant access only to fixed values (...) for one or more of the
    following: ... aws:SourceArn ... s3:DataAccessPointArn
    https://docs.aws.amazon.com/AmazonS3/latest/userguide/access-control-block-public-access.html

    Constrain one of the following condition keys to a fixed value. ... lambda:SourceFunctionArn
    https://docs.aws.amazon.com/lambda/latest/dg/web-functions-permissions.html

    ... the following trusted condition keys are used to complete the evaluation of a resource-based policy for
    non-public access: aws:PrincipalAccount ...
    https://docs.aws.amazon.com/aurora-dsql/latest/userguide/rbp-block-public-access.html

The S3 page names its principal keys only by example ("An AWS principal, user, role, or service principal (e.g.
aws:PrincipalOrgID)"); the IAM user guide names the ones S3 Block Public Access reads:

    In a policy that allows "Principal": "*", also include aws:PrincipalOrgID, aws:PrincipalAccount, or
    aws:PrincipalArn. S3 Block Public Access decides whether a policy is public from a fixed list of condition keys
    like these, ...
    https://docs.aws.amazon.com/IAM/latest/UserGuide/workload-identity-control-access.html

This script copies each list item as it stands, with the keys it names and, for an item whose note says its value
"can contain a wildcard ... as long as the account ID is fixed", that sentence; each sentence elsewhere that names
more of a service's keys, with the keys; and the data type of every key named: an `aws:` key's from the IAM user
guide's global condition keys page ("Data type – ARN"), a service key's from the Service Reference. A page whose
list or sentence is gone or reworded is refused, so a reworded page fails rather than dropping a key. Nothing in the
output is written by hand.

Run from anywhere in the repo:
    python3 tools/aws/fetch_public_access_trusted_keys.py           # rewrite the vendored file from the pages
    python3 tools/aws/fetch_public_access_trusted_keys.py --verify  # online: the file still says what the pages do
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

S3_PAGE = "https://docs.aws.amazon.com/AmazonS3/latest/userguide/access-control-block-public-access.html"
LAMBDA_PAGE = "https://docs.aws.amazon.com/lambda/latest/dg/web-functions-permissions.html"
DSQL_PAGE = "https://docs.aws.amazon.com/aurora-dsql/latest/userguide/rbp-block-public-access.html"
IAM_WORKLOAD_PAGE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/workload-identity-control-access.html"
GLOBAL_KEYS_PAGE = "https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_policies_condition-keys.html"
REFERENCE = "https://servicereference.us-east-1.amazonaws.com/v1/{namespace}/{namespace}.json"
REPO_ROOT = Path(__file__).resolve().parents[2]
OUTPUT = REPO_ROOT / "tools/aws/sources/public-access-trusted-keys.json"

# Each service's list of trusted keys: the page and the words of the paragraph the list follows.
LISTS = {
    "dsql": (DSQL_PAGE, "the following trusted condition keys are used to complete the evaluation of a resource-based "
                        "policy for non-public access"),
    "lambda": (LAMBDA_PAGE, "Constrain one of the following condition keys to a fixed value."),
    "s3": (S3_PAGE, "To be considered non-public, a bucket policy must grant access only to fixed values"),
}
# Each sentence elsewhere naming more of a service's trusted keys: the page and the words of the sentence.
NAMED = {
    "s3": [(IAM_WORKLOAD_PAGE, "S3 Block Public Access decides whether a policy is public from a fixed list of "
                               "condition keys")],
}

PARAGRAPH_RE = re.compile(r"<p>(.*?)</p>", re.S)
LIST_RE = re.compile(r'\s*<div class="itemizedlist">\s*<ul class="itemizedlist">(.*?)</ul>', re.S)
ITEM_RE = re.compile(r'<li class="listitem">(.*?)</li>', re.S)
NOTE_RE = re.compile(r'<div class="awsdocs-note-text">(.*?)</div>', re.S)
CODE_RE = re.compile(r'<code class="code">([^<]*)</code>')
KEY_RE = re.compile(r"^[a-z0-9-]+:[A-Za-z0-9]+$")
FIXED_ACCOUNT_RE = re.compile(r"[^.]*\bcan contain a wildcard\b[^.]*\bas long as the account ID is fixed\.")
SECTION_RE = re.compile(r'id="condition-keys-([a-z0-9]+)"')
DATA_TYPE_RE = re.compile(r"<p><b>(?:<a[^>]*>)?Data type(?:</a>)?</b>\s*(?:&ndash;|–|-)\s*(.*?)</p>", re.S)


def text(fragment: str) -> str:
    """A fragment of a page as text: inline markup dropped, other tags read as a space, spaces collapsed."""
    inline = re.sub(r"</?(?:a|b|code|em|i|span|strong|awsui-icon)\b[^>]*>", "", fragment)
    return re.sub(r"\s+", " ", html.unescape(re.sub(r"<[^>]+>", " ", inline))).strip()


def keys_in(fragment: str) -> list[str]:
    """The condition keys a fragment names in code, in the order it names them."""
    found = []
    for code in CODE_RE.findall(fragment):
        name = html.unescape(code).strip()
        if KEY_RE.match(name) and name not in found:
            found.append(name)
    return found


def read_list(page: str, url: str, intro: str) -> dict:
    """The list right after the paragraph of the given words, each item as it stands with the keys it names."""
    for paragraph in PARAGRAPH_RE.finditer(page):
        sentence = text(paragraph.group(1))
        if intro not in sentence:
            continue
        listed = LIST_RE.match(page, paragraph.end())
        if listed is None or "<ul" in listed.group(1):
            raise ValueError(f"{url} gives no list of keys right after '{intro}': its layout changed")
        items = []
        for item in ITEM_RE.findall(listed.group(1)):
            first = PARAGRAPH_RE.search(item)
            if first is None:
                raise ValueError(f"{url} lists an item with no paragraph after '{intro}': its layout changed")
            entry = {"text": text(first.group(1)), "keys": keys_in(first.group(1))}
            for note in NOTE_RE.findall(item):
                fixed = FIXED_ACCOUNT_RE.search(text(note))
                if fixed:
                    entry["fixedAccount"] = fixed.group(0).strip()
            items.append(entry)
        if not any(item["keys"] for item in items):
            raise ValueError(f"{url}'s list after '{intro}' names no condition key: its layout changed")
        return {"page": url, "sentence": sentence, "items": items}
    raise ValueError(f"{url} has no paragraph saying '{intro}': it was reworded")


def read_named(page: str, url: str, words: str) -> dict:
    """The paragraph holding the given words, as it stands, with the keys it names."""
    for paragraph in PARAGRAPH_RE.finditer(page):
        sentence = text(paragraph.group(1))
        if words in sentence:
            keys = keys_in(paragraph.group(1))
            if not keys:
                raise ValueError(f"{url}'s paragraph saying '{words}' names no condition key: it was reworded")
            return {"page": url, "sentence": sentence, "keys": keys}
    raise ValueError(f"{url} has no paragraph saying '{words}': it was reworded")


def global_data_types(page: str) -> dict[str, str | None]:
    """Each section of the IAM user guide's global condition keys page, by its name in lower case, with the data type
    it gives, None for a section that gives none."""
    sections = list(SECTION_RE.finditer(page))
    types: dict[str, str | None] = {}
    for index, section in enumerate(sections):
        end = sections[index + 1].start() if index + 1 < len(sections) else len(page)
        found = DATA_TYPE_RE.search(page, section.end(), end)
        types[section.group(1)] = text(found.group(1)) if found else None
    if not any(types.values()):
        raise ValueError(f"{GLOBAL_KEYS_PAGE} gives no key a data type: its layout changed")
    return types


def reference_data_types(reference: dict) -> dict[str, str]:
    """Each of a service's condition keys with the one type the Service Reference gives it."""
    types = {}
    for key in reference.get("ConditionKeys", []):
        given = key.get("Types", [])
        if len(given) == 1:
            types[key["Name"]] = given[0]
    return types


def build(fetch) -> dict:
    lists = {service: read_list(fetch(url), url, intro) for service, (url, intro) in sorted(LISTS.items())}
    named = {service: [read_named(fetch(url), url, words) for url, words in sentences]
             for service, sentences in sorted(NAMED.items())}
    keys = sorted({key for listed in lists.values() for item in listed["items"] for key in item["keys"]}
                  | {key for sentences in named.values() for sentence in sentences for key in sentence["keys"]})
    global_types = global_data_types(fetch(GLOBAL_KEYS_PAGE))
    references: dict[str, dict[str, str]] = {}
    data_types = {}
    undocumented = []
    for key in keys:
        namespace, name = key.split(":", 1)
        if namespace == "aws":
            if name.lower() not in global_types:
                undocumented.append(key)
            elif global_types[name.lower()] is None:
                raise ValueError(f"{GLOBAL_KEYS_PAGE} gives {key} a section but no data type: its layout changed")
            else:
                data_types[key] = {"type": global_types[name.lower()], "source": GLOBAL_KEYS_PAGE}
            continue
        if namespace not in references:
            references[namespace] = reference_data_types(json.loads(fetch(REFERENCE.format(namespace=namespace))))
        if key not in references[namespace]:
            raise ValueError(f"the Service Reference gives {key} no single type")
        data_types[key] = {"type": references[namespace][key], "source": REFERENCE.format(namespace=namespace)}
    return {
        "_source": {
            "pages": sorted({url for url, _ in LISTS.values()}
                            | {url for sentences in NAMED.values() for url, _ in sentences} | {GLOBAL_KEYS_PAGE}),
            "fetcher": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "Each service's list of the condition keys its block public access page trusts, each item as it "
                    "stands with the keys it names, each sentence elsewhere naming more of a service's keys, and the "
                    "data type AWS gives each key: the IAM user guide's for an aws: key, the Service Reference's for "
                    "a service key. `undocumented` lists the aws: keys the IAM user guide gives no section, which "
                    "have no data type here.",
        },
        "lists": lists,
        "named": named,
        "dataTypes": data_types,
        "undocumented": undocumented,
    }


def fetch_url(url: str) -> str:
    request = urllib.request.Request(url, headers={"User-Agent": "floci-tools"})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read().decode("utf-8")


def stale(vendored: dict, built: dict) -> bool:
    """Whether the pages now give something other than the vendored file, its date aside."""
    return any(vendored.get(key) != built[key] for key in built if key != "_source")


def main(argv: list[str] | None = None, fetch=fetch_url) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--verify", action="store_true", help="online: the vendored file matches the pages")
    args = parser.parse_args(argv)
    try:
        built = build(fetch)
    except OSError as e:
        print(f"error: could not read a page ({e})", file=sys.stderr)
        return 2
    except (ValueError, KeyError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    if args.verify:
        vendored = json.loads(OUTPUT.read_text(encoding="utf-8"))
        if stale(vendored, built):
            print(f"error: {OUTPUT.relative_to(REPO_ROOT)} no longer says what the pages do: run "
                  f"tools/aws/fetch_public_access_trusted_keys.py and then make public-access-trusted-keys-sync",
                  file=sys.stderr)
            return 1
        print(f"{OUTPUT.relative_to(REPO_ROOT)} matches its pages")
        return 0
    OUTPUT.write_text(json.dumps(built, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {OUTPUT.relative_to(REPO_ROOT)} ({len(built['lists'])} lists, {len(built['dataTypes'])} data types)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
